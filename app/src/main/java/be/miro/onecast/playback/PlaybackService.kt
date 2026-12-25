package be.miro.onecast.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import be.miro.onecast.OnecastApp
import be.miro.onecast.data.AppSettings
import be.miro.onecast.data.Podcast
import be.miro.onecast.data.QueuedSource
import be.miro.onecast.widget.WidgetState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Background audio playback via Media3. Media3 supplies the media notification and
 * lock-screen controls automatically; this service adds podcast-specific behaviour:
 * persisting the resume position and auto-marking an episode played when it finishes.
 *
 * It's a library service: [MediaLibrary] lets Android Auto, watches and voice assistants browse and
 * search the user's podcasts and start an episode from there.
 */
class PlaybackService : MediaLibraryService() {

    private var session: MediaLibrarySession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var progressJob: Job? = null

    /** The ExoPlayer itself (the session holds a wrapper): volume, silence skipping, audio session. */
    private var exoPlayer: ExoPlayer? = null

    private val repository get() = (application as OnecastApp).repository
    private val settings get() = (application as OnecastApp).settings

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        isRunning = true

        // Podcast audio URLs almost always redirect through tracking/CDN hosts,
        // often across http<->https. Allow that and send a User-Agent CDNs accept.
        val httpDataSourceFactory = DefaultHttpDataSource.Factory()
            .setUserAgent("OnecastApp/1.0 (Android)")
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(30_000)
            .setReadTimeoutMs(30_000)
        // Wrapped so the tracking-redirect chain is walked once per URL rather than on every open
        // (see RedirectCachingDataSource) — that chain is most of the wait before the first sound.
        val mediaSourceFactory = DefaultMediaSourceFactory(
            RedirectCachingDataSource.Factory(
                DefaultDataSource.Factory(this, httpDataSourceFactory),
            ),
        )

        // Start playback as soon as a small amount of audio is buffered instead of the Media3
        // default 2.5s. Podcasts are low-bitrate speech, so half a second of audio is a few KB —
        // it arrives in the first packets after the connection is up, and waiting for more just
        // adds dead time to every start. Keep the (generous) steady-state buffer so playback stays
        // smooth once it's going, and refill more before resuming from an actual stall.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
                DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
                /* bufferForPlaybackMs = */ 500,
                /* bufferForPlaybackAfterRebufferMs = */ 2_000,
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                    .setUsage(C.USAGE_MEDIA)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            // Hold a CPU (and Wi-Fi) wake lock while playing. Without it the device is free to sleep
            // with the screen off once the loader goes idle — which a local file reaches within
            // seconds, having buffered the whole look-ahead from disk — and playback silently stops
            // until the app is reopened. NETWORK covers local files too; the locks are only held
            // while actually playing.
            .setWakeMode(C.WAKE_MODE_NETWORK)
            // The user-configured skip amounts drive the notification / lock-screen seek buttons.
            // The in-app controls seek by the latest value directly (see PlayerConnection), so they
            // stay in sync even while this (long-lived) service keeps the increments it was built with.
            .setSeekBackIncrementMs(settings.rewindSeconds * 1000L)
            .setSeekForwardIncrementMs(settings.forwardSeconds * 1000L)
            .build()
        exoPlayer = player
        player.skipSilenceEnabled = settings.skipSilence
        player.setPlaybackSpeed(settings.playbackSpeed)

        player.addListener(playerListener)
        // ExoPlayer usually has its audio session from the start, so no change is ever reported.
        attachLoudness(player.audioSessionId)
        // A process killed mid-playback leaves the widget's snapshot saying "playing", which would
        // make its button show Pause (and do the opposite). Nothing is playing in a fresh service.
        WidgetState.read(this)?.takeIf { it.isPlaying }?.let { s ->
            WidgetState.update(
                this, s.episodeId, s.title, s.podcastTitle, s.artworkUrl,
                isPlaying = false, positionMs = s.positionMs, durationMs = s.durationMs, speed = s.speed,
            )
            WidgetState.notifyWidgets(this)
        }
        // Wrap so a finished episode replays from the start when the user hits play again; a raw
        // Media3 player ignores play() in STATE_ENDED, which otherwise leaves every play button
        // (full player, mini-player, widget, notification) dead once an episode reaches the end.
        val library = MediaLibrary(this, repository, settings, scope)
        session = MediaLibrarySession.Builder(this, SessionPlayer(player, ::rewindOnResume), library).build()
            .also(library::announceChanges)
        restoreLastEpisode(player)
        // Keep the head of Up Next lined up behind the current episode, re-checked whenever the
        // queue changes (including a queued episode's download finishing or being deleted) or the
        // player's playlist changes. collectLatest: a newer change supersedes a sync still waiting
        // on the database.
        scope.launch {
            combine(
                repository.observeQueueSources(),
                upNextSyncRequests.onStart { emit(Unit) },
            ) { sources, _ -> sources }.collectLatest { sources -> syncUpNext(player, sources) }
        }
        // The sleep timer is set from the player screen; follow it here. A change to or from "end of
        // episode" also changes what's lined up behind the current episode (see syncUpNext).
        scope.launch {
            var wasEndOfEpisode = SleepTimer.stopsAtEpisodeEnd
            SleepTimer.state.collect { state ->
                if (state == null) exoPlayer?.volume = 1f
                if (SleepTimer.stopsAtEpisodeEnd != wasEndOfEpisode) {
                    wasEndOfEpisode = SleepTimer.stopsAtEpisodeEnd
                    upNextSyncRequests.tryEmit(Unit)
                }
                updateShakeListener()
                updateTicker()
            }
        }
        getSharedPreferences(AppSettings.PREFS_NAME, MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(prefsListener)
        // The widget isn't refreshed while the screen is off (nobody can see it); catch it up the
        // moment the screen comes back on so it never shows a stale position.
        val screenOn = IntentFilter(Intent.ACTION_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenOnReceiver, screenOn, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenOnReceiver, screenOn)
        }
    }

    private val screenOnReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            session?.player?.let { pushWidgetState(it) }
        }
    }

    /**
     * Reloads the episode that was loaded when the service was last torn down, paused at its saved
     * position. Because this service only runs in the foreground while actually playing, an episode
     * that was picked but never played is otherwise lost as soon as the app is backgrounded.
     */
    private fun restoreLastEpisode(player: Player) {
        val episodeId = settings.lastEpisodeId
        if (episodeId < 0 || player.currentMediaItem != null) return
        scope.launch {
            val episode = repository.getEpisode(episodeId) ?: return@launch
            val podcast = repository.getPodcast(episode.podcastId)
            // The user may have started something else while we were loading from the DB.
            if (player.currentMediaItem != null) return@launch
            val startAt = if (episode.isPlayed) 0L else episode.positionMs
            VideoMode.load(player, episode, podcast, startAt, settings.preloadVideo)
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = session?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        isRunning = false
        progressJob?.cancel()
        tickJob?.cancel()
        podcastJob?.cancel()
        // The timer only means something while there's playback for it to stop.
        SleepTimer.cancel()
        setShakeListening(false)
        getSharedPreferences(AppSettings.PREFS_NAME, MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(prefsListener)
        loudness?.release()
        loudness = null
        runCatching { unregisterReceiver(screenOnReceiver) }
        session?.let {
            saveCurrentPosition(it.player, heard = it.player.playWhenReady)
            listening.stop(it.player.currentPosition, SystemClock.elapsedRealtime())
        }
        session?.run {
            player.removeListener(playerListener)
            player.release()
            release()
        }
        session = null
        exoPlayer = null
        scope.cancel()
        super.onDestroy()
    }

    /** Nudges [syncUpNext] to run again with the queue as it stands. */
    private val upNextSyncRequests = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Resume positions of episodes lined up by [syncUpNext], applied once the player reaches them. */
    private val upNextStartPositions = mutableMapOf<Long, Long>()

    /**
     * Keeps the head of the Up Next queue loaded as the player's *next* media item, so that when the
     * current episode finishes ExoPlayer moves straight on to it.
     *
     * The alternative — waiting for [Player.STATE_ENDED] and loading the next episode then — breaks
     * with the screen off: Media3 drops this service out of the foreground the moment playback ends,
     * and Android 12+ won't let a backgrounded app bring it back, so the next episode starts in a
     * plain background service that the system stops (or freezes) a minute or two later. Moving
     * between playlist items never leaves the playing state, so the foreground service survives.
     *
     * The playlist is kept to at most [current, next]; [onAdvancedToQueued] trims what's behind.
     */
    private suspend fun syncUpNext(player: Player, queue: List<QueuedSource>) {
        val currentId = MediaItems.episodeId(player.currentMediaItem) ?: return
        // Already finished: a new item after it would start playing on its own (playWhenReady is
        // still set), long after the user stopped listening. [advanceToQueuedEpisode] covers it.
        if (player.playbackState == Player.STATE_ENDED) return
        // The sleep timer stops at the end of this episode: with nothing lined up the player ends
        // instead of handing over (see onPlaybackStateChanged).
        if (SleepTimer.stopsAtEpisodeEnd) {
            dropItemsAfterCurrent(player)
            return
        }
        val nextSource = queue.firstOrNull { it.episodeId != currentId }
        if (nextSource == null) {
            dropItemsAfterCurrent(player)
            return
        }
        val nextId = nextSource.episodeId
        // Already lined up from the same source. A download that finished (or was deleted) since
        // means the item points at the wrong place — a stream when there's now a file, or a file
        // that's gone — so it's rebuilt rather than left to fail at the handover.
        if (lineUpNextId(player) == nextId && linedUpDownloadPath == nextSource.downloadPath) return
        val next = repository.getEpisode(nextId)
        val podcast = next?.let { repository.getPodcast(it.podcastId) }
        // The player may have moved on while the database was read.
        if (MediaItems.episodeId(player.currentMediaItem) != currentId) return
        dropItemsAfterCurrent(player)
        if (next == null) return
        upNextStartPositions[nextId] = if (next.isPlayed) 0L else next.positionMs
        // Recorded as the queue reported it (not as just read), so the re-check that this very
        // playlist edit triggers matches at once instead of rebuilding the item again.
        linedUpDownloadPath = nextSource.downloadPath
        player.addMediaItem(
            MediaItems.fromEpisode(next, podcast, loadVideo = next.hasVideo && settings.preloadVideo),
        )
    }

    /** The download path the lined-up item was built with (see [syncUpNext]). */
    private var linedUpDownloadPath: String? = null

    private fun lineUpNextId(player: Player): Long? {
        val index = player.currentMediaItemIndex + 1
        if (index >= player.mediaItemCount) return null
        return MediaItems.episodeId(player.getMediaItemAt(index))
    }

    private fun dropItemsAfterCurrent(player: Player) {
        val after = player.currentMediaItemIndex + 1
        if (after < player.mediaItemCount) player.removeMediaItems(after, player.mediaItemCount)
    }

    /**
     * The player moved into the episode [syncUpNext] lined up: by itself when the last one finished
     * ([finished]), or because the user skipped ahead from the notification / headset. It's now the
     * current episode, so it leaves the queue, and the finished one is marked played.
     */
    private fun onAdvancedToQueued(player: Player, item: MediaItem, previousId: Long, finished: Boolean) {
        val episodeId = MediaItems.episodeId(item) ?: return
        player.removeMediaItems(0, player.currentMediaItemIndex)
        VideoMode.advanced(player, item, settings.preloadVideo)
        val startAt = upNextStartPositions.remove(episodeId) ?: 0L
        if (startAt > 0) player.seekTo(startAt)
        scope.launch {
            if (finished && previousId >= 0) repository.setPlayed(previousId, true)
            repository.removeFromQueue(episodeId)
        }
    }

    /**
     * With "Queue newer episodes" on, the episode that follows [episodeId] belongs in Up Next: run
     * whenever an episode starts playing or a new one loads — however it got there (the app, the
     * queue advancing, the notification, the widget) — and appends it if it's missing (an episode
     * already queued keeps its place).
     */
    private fun ensureNextQueued(episodeId: Long) {
        if (episodeId < 0 || !settings.autoQueueNewer) return
        scope.launch { repository.ensureNextEpisodeQueued(episodeId) }
    }

    private val playerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val episodeId = MediaItems.episodeId(mediaItem) ?: -1L
            val previousId = settings.lastEpisodeId
            val player = session?.player
            if (mediaItem != null && player != null && player.currentMediaItemIndex > 0 &&
                (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
            ) {
                onAdvancedToQueued(
                    player, mediaItem, previousId,
                    finished = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO,
                )
            }
            upNextSyncRequests.tryEmit(Unit)
            // A new episode is always listened to, never watched. Guarded on the id because
            // switching the *same* episode between its audio and video file also lands here.
            val newEpisode = episodeId != settings.lastEpisodeId
            if (newEpisode) VideoMode.reset()
            // Same episode (its audio/video source swapped, or reloaded): keep its podcast's
            // settings as they are; a different one picks up its own podcast's.
            if (newEpisode || podcastJob == null) followPodcast(episodeId, applyStart = true)
            if (newEpisode) ensureNextQueued(episodeId)
            // Remember what's loaded so it survives the service being killed while paused.
            settings.lastEpisodeId = episodeId
            // Unloaded rather than swapped — the episode was deleted out from under the player.
            // Nothing else pushes widget state for a null item, so the widget would otherwise keep
            // offering to play something that no longer exists.
            if (mediaItem == null) {
                WidgetState.clear(applicationContext)
                WidgetState.notifyWidgets(applicationContext)
            }
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            // The playlist was replaced or edited. Usually that also moves to another item (and
            // onMediaItemTransition re-syncs), but replacing the current episode with an identical
            // item — the user starting the episode that's already loaded — reports no transition,
            // and would silently drop the episode lined up behind it.
            if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) upNextSyncRequests.tryEmit(Unit)
        }

        override fun onPlayerError(error: PlaybackException) {
            // Video is an extra, not the episode: if its decoder fails, keep the audio going.
            session?.player?.let { VideoMode.recoverFromError(it, error) }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            val player = session?.player ?: return
            // Skipping silence also reports a jump, but it's part of listening (and measured by it).
            if (reason != Player.DISCONTINUITY_REASON_SILENCE_SKIP) {
                listening.stop(oldPosition.positionMs, SystemClock.elapsedRealtime())
                trackListening(player)
            }
            val oldId = MediaItems.episodeId(oldPosition.mediaItem)
            val newId = MediaItems.episodeId(newPosition.mediaItem)
            if (oldId != null && oldId != newId) {
                // Leaving an episode for another one (a new pick, or Next from the notification):
                // keep the exact spot it was left at — the periodic save can be seconds behind. A
                // finished one was already marked played and reset to the start.
                if (reason != Player.DISCONTINUITY_REASON_AUTO_TRANSITION && oldId != endedEpisodeId) {
                    persistPosition(
                        oldId, oldPosition.positionMs, 0L,
                        heardAt = if (player.playWhenReady) System.currentTimeMillis() else null,
                    )
                }
            } else if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                // A seek while paused is otherwise never saved (saves follow play/pause and the
                // while-playing loop), and the widget's progress bar would stay where it was.
                saveCurrentPosition(player)
                // The user picked this spot while paused: smart rewind leaves it alone.
                if (!player.playWhenReady && newId != null) positionChosen(newId)
                pushWidgetState(player, progressOnly = true)
            }
        }

        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            session?.player?.let {
                restartListening(it)
                pushWidgetState(it, progressOnly = true) // the launcher counts on at this speed
            }
            // The speed chip moved: remember it as the app-wide speed, unless this episode's podcast
            // has a speed of its own (then the change is just for this episode).
            val podcast = currentPodcast ?: return
            val playing = MediaItems.episodeId(session?.player?.currentMediaItem) ?: return
            if (playing != podcastForEpisode) return
            if (podcast.playbackSpeed <= 0f) settings.playbackSpeed = playbackParameters.speed
        }

        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            attachLoudness(audioSessionId)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            session?.player?.let { player ->
                restartListening(player)
                if (isPlaying && MediaItems.episodeId(player.currentMediaItem) == endedEpisodeId) {
                    endedEpisodeId = -1L // replaying it: its position counts again
                }
                // Also "not playing" while a new episode buffers, which hasn't been heard yet; only a
                // pause, or another app taking over the sound (a call), ends a stretch of listening.
                val stopped = !isPlaying && (!player.playWhenReady ||
                    player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE)
                saveCurrentPosition(player, heard = stopped)
                pushWidgetState(player)
                if (isPlaying) MediaItems.episodeId(player.currentMediaItem)?.let { ensureNextQueued(it) }
            }
            // Periodic saving only matters while the position is moving; a paused player is saved
            // once, right here, and then left alone instead of waking up every few seconds.
            if (isPlaying) startProgressLoop() else stopProgressLoop()
            updateTicker()
        }

        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
            // The call is over and playback carries on by itself, without anyone pressing play.
            val player = session?.player ?: return
            if (playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE && player.playWhenReady) {
                rewindOnResume(player)
            }
        }

        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
            session?.player?.let { pushWidgetState(it) }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState != Player.STATE_ENDED) return
            val player = session?.player ?: return
            val episodeId = MediaItems.episodeId(player.currentMediaItem) ?: return
            endedEpisodeId = episodeId
            // Sleep timer "end of episode": this is it. Line up what's next, but leave it paused.
            val sleeping = SleepTimer.stopsAtEpisodeEnd
            if (sleeping) SleepTimer.cancel()
            scope.launch {
                repository.setPlayed(episodeId, true)
                advanceToQueuedEpisode(player, autoplay = !sleeping)
            }
        }
    }

    /**
     * Fallback for when nothing was lined up in time (see [syncUpNext]) — e.g. an episode queued in
     * the last seconds: autoplay the head of Up Next once the current episode has ended. With an
     * empty queue nothing loads, so the finished item stays put and [SessionPlayer] can
     * replay it.
     */
    private suspend fun advanceToQueuedEpisode(player: Player, autoplay: Boolean = true) {
        // The user may have loaded something else between the episode ending and this running; only
        // follow the queue while the player is still parked at the end of the finished item. Read
        // everything first and re-check right before popping, so a fresh choice isn't overridden and
        // the queue isn't disturbed when we bail.
        if (player.playbackState != Player.STATE_ENDED) return
        val nextId = repository.peekNextId() ?: return
        val next = repository.getEpisode(nextId) ?: return
        val podcast = repository.getPodcast(next.podcastId)
        if (player.playbackState != Player.STATE_ENDED) return
        repository.removeFromQueue(nextId)
        val startAt = if (next.isPlayed) 0L else next.positionMs
        VideoMode.load(player, next, podcast, startAt, settings.preloadVideo)
        if (autoplay) player.play() else player.pause()
    }

    /**
     * Mirrors the player's current episode + playing state for the home-screen widget. With
     * [progressOnly], only the position moved, so the widget gets a light partial update instead of
     * a full re-render (which ships the artwork bitmap across to the launcher again).
     */
    private fun pushWidgetState(player: Player, progressOnly: Boolean = false) {
        val item = player.currentMediaItem ?: return
        val episodeId = MediaItems.episodeId(item) ?: return
        val metadata = player.mediaMetadata
        WidgetState.update(
            context = applicationContext,
            episodeId = episodeId,
            title = metadata.title?.toString() ?: "",
            podcastTitle = metadata.artist?.toString() ?: "",
            artworkUrl = metadata.artworkUri?.toString(),
            isPlaying = player.isPlaying,
            positionMs = player.currentPosition,
            durationMs = player.duration.takeIf { it > 0 } ?: 0L,
            speed = player.playbackParameters.speed,
        )
        WidgetState.notifyWidgets(applicationContext, progressOnly)
    }

    private fun startProgressLoop() {
        if (progressJob?.isActive == true) return
        val power = getSystemService(PowerManager::class.java)
        progressJob = scope.launch {
            while (isActive) {
                delay(PROGRESS_SAVE_INTERVAL_MS)
                val player = session?.player ?: break
                if (!player.isPlaying) break
                saveCurrentPosition(player, heard = true)
                listening.flushIfDue(player.currentPosition, SystemClock.elapsedRealtime())
                // Keep the home-screen widget's progress bar advancing — but only while someone can
                // see it. Playback holds a wake lock, so with the screen off this loop keeps running
                // and would otherwise have the launcher redraw an invisible widget every 5 seconds
                // for the whole episode. [screenOnReceiver] catches the widget up on screen-on.
                if (power?.isInteractive != false) pushWidgetState(player, progressOnly = true)
            }
        }
    }

    private fun stopProgressLoop() {
        progressJob?.cancel()
        progressJob = null
    }

    /** The episode that last played to its end, whose position must not be written back. */
    private var endedEpisodeId = -1L

    /**
     * Reads playback position on the player thread, then persists off the main thread. [heard] when
     * the episode was being listened to up to this position (see [rewindOnResume]).
     */
    private fun saveCurrentPosition(player: Player, heard: Boolean = false) {
        val item: MediaItem = player.currentMediaItem ?: return
        val episodeId = MediaItems.episodeId(item) ?: return
        // A finished episode should resume from the start, not its very end. setPlayed (on
        // STATE_ENDED) clears this too, but the two writes race, so make this one authoritative.
        val position = if (player.playbackState == Player.STATE_ENDED) 0L else player.currentPosition
        val duration = player.duration.takeIf { it > 0 } ?: 0L
        val now = System.currentTimeMillis()
        if (heard) lastHeard = Heard(episodeId, now)
        persistPosition(episodeId, position, duration, heardAt = if (heard) now else null)
    }

    /**
     * On the app's scope, not this service's: the save from [onDestroy] would otherwise be
     * cancelled along with the service scope before it ever ran.
     */
    private fun persistPosition(episodeId: Long, position: Long, duration: Long, heardAt: Long?) {
        val repository = repository
        (application as OnecastApp).appScope.launch {
            repository.savePosition(episodeId, position, heardAt)
            if (duration > 0) repository.saveDurationIfUnknown(episodeId, duration)
        }
    }

    // ── Smart rewind ───────────────────────────────────────────────────────

    /** When [episodeId] was last heard; [at] is 0 when there's nothing to rewind for. */
    private data class Heard(val episodeId: Long, val at: Long)

    /** The episode last heard or moved here. Any other one's time is in the database. */
    private var lastHeard: Heard? = null

    /**
     * The current episode starts playing again: go back a little when it's been a while, so the user
     * can pick up the thread. Runs from every way of resuming, and starting another episode can reach
     * it twice (from "play" and from [followPodcast]), so the first call claims the episode by
     * setting [lastHeard] to now.
     */
    private fun rewindOnResume(player: Player) {
        val episodeId = MediaItems.episodeId(player.currentMediaItem) ?: return
        val known = lastHeard?.takeIf { it.episodeId == episodeId }
        lastHeard = Heard(episodeId, System.currentTimeMillis())
        if (!settings.smartRewind) return
        if (known != null) {
            rewindAfter(player, known.at)
            return
        }
        scope.launch {
            val heardAt = repository.getEpisode(episodeId)?.lastHeardAt ?: return@launch
            if (MediaItems.episodeId(player.currentMediaItem) == episodeId) rewindAfter(player, heardAt)
        }
    }

    private fun rewindAfter(player: Player, heardAt: Long) {
        if (heardAt <= 0L) return
        val amount = SmartRewind.amountMs(System.currentTimeMillis() - heardAt)
        if (amount == 0L) return
        val position = player.currentPosition
        // Not back into an intro the podcast skips.
        val introMs = (currentPodcast?.skipIntroSeconds ?: 0) * 1000L
        val target = (position - amount).coerceAtLeast(minOf(introMs, position))
        if (target >= position) return
        player.seekTo(target)
        // Saved at once: paused again before it even buffered, it would otherwise go back a second
        // time the next time the app starts.
        val episodeId = MediaItems.episodeId(player.currentMediaItem) ?: return
        persistPosition(episodeId, target, 0L, heardAt = System.currentTimeMillis())
    }

    private fun positionChosen(episodeId: Long) {
        lastHeard = Heard(episodeId, 0L)
        val position = session?.player?.currentPosition ?: return
        persistPosition(episodeId, position, 0L, heardAt = 0L)
    }

    // ── Listening stats ────────────────────────────────────────────────────

    /** On the app's scope for the same reason as [persistPosition]. */
    private val listening = ListeningTracker { episodeId, listenedMs, speedSavedMs, silenceSavedMs ->
        val repository = repository
        val day = EpochDay.of(System.currentTimeMillis())
        (application as OnecastApp).appScope.launch {
            repository.recordListening(episodeId, day, listenedMs, speedSavedMs, silenceSavedMs)
        }
    }

    /** Playing started or stopped, or the speed or silence skipping changed: close the stretch so far. */
    private fun restartListening(player: Player) {
        listening.stop(player.currentPosition, SystemClock.elapsedRealtime())
        trackListening(player)
    }

    private fun trackListening(player: Player) {
        if (!player.isPlaying) return
        val episodeId = MediaItems.episodeId(player.currentMediaItem) ?: return
        listening.start(
            episodeId,
            player.currentPosition,
            player.playbackParameters.speed,
            exoPlayer?.skipSilenceEnabled == true,
            SystemClock.elapsedRealtime(),
        )
    }

    // ── Per-podcast settings ───────────────────────────────────────────────

    /** The podcast of the loaded episode, kept current so a change in its settings applies at once. */
    private var currentPodcast: Podcast? = null

    /** The episode [currentPodcast] was looked up for. */
    private var podcastForEpisode = -1L
    private var podcastJob: Job? = null

    /**
     * Follows the podcast of [episodeId]. With [applyStart], its first reading also starts the
     * episode the podcast's way: its speed (or the app-wide one), and past its intro.
     */
    private fun followPodcast(episodeId: Long, applyStart: Boolean) {
        podcastJob?.cancel()
        currentPodcast = null
        podcastForEpisode = -1L
        if (episodeId < 0) {
            podcastJob = null
            updateTicker()
            return
        }
        podcastJob = scope.launch {
            val episode = repository.getEpisode(episodeId) ?: return@launch
            var first = applyStart
            repository.observePodcast(episode.podcastId).collect { podcast ->
                val player = session?.player ?: return@collect
                if (MediaItems.episodeId(player.currentMediaItem) != episodeId) return@collect
                val previous = currentPodcast
                currentPodcast = podcast
                podcastForEpisode = episodeId
                val speed = podcast?.playbackSpeed?.takeIf { it > 0f } ?: settings.playbackSpeed
                if (first) {
                    first = false
                    if (player.playbackParameters.speed != speed) player.setPlaybackSpeed(speed)
                    skipIntro(player, podcast)
                    // Started while something was already playing, so nobody pressed play for it.
                    if (player.playWhenReady) rewindOnResume(player)
                } else if (previous != null && podcast != null && previous.playbackSpeed != podcast.playbackSpeed) {
                    // The podcast's speed was just changed (its settings sheet): this episode follows.
                    player.setPlaybackSpeed(speed)
                }
                updateTicker()
            }
        }
    }

    /** Starts the episode after its intro — only from the very start, never over a resume point. */
    private fun skipIntro(player: Player, podcast: Podcast?) {
        val introMs = (podcast?.skipIntroSeconds ?: 0) * 1000L
        if (introMs <= 0 || player.currentPosition >= introMs) return
        val duration = player.duration.takeIf { it > 0 } ?: MediaItems.durationMs(player.currentMediaItem)
        // Shorter than the bit to skip (a trailer, a bonus clip): play it whole.
        if (duration in 1..introMs * 2) return
        player.seekTo(introMs)
    }

    /**
     * The episode just played into its podcast's outro: count it as finished. With something lined
     * up that means moving on to it; otherwise jumping to the end, which ends the episode as usual.
     */
    private fun skipOutro(player: Player) {
        val episodeId = MediaItems.episodeId(player.currentMediaItem) ?: return
        if (player.hasNextMediaItem()) {
            scope.launch { repository.setPlayed(episodeId, true) }
            endedEpisodeId = episodeId
            player.seekToNextMediaItem()
        } else {
            player.seekTo(player.duration)
        }
    }

    // ── Sleep timer, outro: a short tick while playing ─────────────────────

    private var tickJob: Job? = null

    /** Where the last tick found the player, to tell playing into the outro from seeking into it. */
    private var lastTickPosition = -1L

    /** Runs the tick only while it has something to watch: a sleep timer or an outro to skip. */
    private fun updateTicker() {
        val player = session?.player
        val outro = (currentPodcast?.skipOutroSeconds ?: 0) > 0
        val needed = player != null && player.isPlaying && (SleepTimer.isActive || outro)
        if (!needed) {
            tickJob?.cancel()
            tickJob = null
            return
        }
        if (tickJob?.isActive == true) return
        tickJob = scope.launch {
            var last = SystemClock.elapsedRealtime()
            lastTickPosition = -1L
            while (isActive) {
                delay(TICK_MS)
                val p = session?.player ?: break
                if (!p.isPlaying) break
                val now = SystemClock.elapsedRealtime()
                tick(p, now - last)
                last = now
            }
        }
    }

    private fun tick(player: Player, elapsedMs: Long) {
        val position = player.currentPosition
        val duration = player.duration
        // Outro: only when playback runs into it, not when the user seeks there to listen.
        val outroMs = (currentPodcast?.skipOutroSeconds ?: 0) * 1000L
        if (outroMs > 0 && duration > outroMs * 2 && podcastForEpisode == MediaItems.episodeId(player.currentMediaItem)) {
            val start = duration - outroMs
            val crossed = lastTickPosition in 0 until start && position >= start &&
                position - lastTickPosition < OUTRO_CROSSING_WINDOW_MS
            lastTickPosition = position
            if (crossed) {
                lastTickPosition = -1L
                skipOutro(player)
                return
            }
        }

        val timer = SleepTimer.state.value ?: return
        val left = when (val mode = timer.mode) {
            is SleepTimer.Mode.Duration -> SleepTimer.countDown(elapsedMs)
            is SleepTimer.Mode.EndOfChapter -> {
                // Another episode is playing now (picked by the user, or the chapter was the
                // episode's last): that chapter is over.
                if (MediaItems.episodeId(player.currentMediaItem) != mode.episodeId) 0L
                else ((mode.positionMs - position) / player.playbackParameters.speed).toLong()
            }
            // Ends with the episode (see onPlaybackStateChanged); nothing to count.
            SleepTimer.Mode.EndOfEpisode -> return
        }
        if (left <= 0L) {
            player.pause()
            SleepTimer.cancel() // the state collector puts the volume back
            return
        }
        exoPlayer?.volume = if (left < SleepTimer.FADE_MS) left.toFloat() / SleepTimer.FADE_MS else 1f
    }

    // ── Shake to extend ────────────────────────────────────────────────────

    private var shakeListening = false
    private var lastShakeAt = 0L

    private val shakeListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val (x, y, z) = event.values
            val g = kotlin.math.sqrt(x * x + y * y + z * z) / SensorManager.GRAVITY_EARTH
            if (g < SHAKE_THRESHOLD_G) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastShakeAt < SHAKE_DEBOUNCE_MS) return
            lastShakeAt = now
            if (SleepTimer.restart()) {
                exoPlayer?.volume = 1f
                buzz()
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    /** Listens for a shake only while a countdown is running and the user wants it. */
    private fun updateShakeListener() {
        val mode = SleepTimer.state.value?.mode
        setShakeListening(mode is SleepTimer.Mode.Duration && settings.sleepTimerShake)
    }

    private fun setShakeListening(listen: Boolean) {
        if (listen == shakeListening) return
        val sensors = getSystemService(SensorManager::class.java) ?: return
        if (listen) {
            val accelerometer = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
            shakeListening = sensors.registerListener(shakeListener, accelerometer, SensorManager.SENSOR_DELAY_UI)
        } else {
            sensors.unregisterListener(shakeListener)
            shakeListening = false
        }
    }

    /** A short buzz, so a shake in the dark is felt to have worked. */
    private fun buzz() {
        val vibrator = getSystemService(Vibrator::class.java) ?: return
        if (!vibrator.hasVibrator()) return
        runCatching { vibrator.vibrate(VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE)) }
    }

    // ── Skip silence, volume boost ─────────────────────────────────────────

    private var loudness: LoudnessEnhancer? = null

    /** The boost lives on the player's audio session, so it's rebuilt whenever that changes. */
    private fun attachLoudness(audioSessionId: Int) {
        loudness?.release()
        loudness = null
        if (audioSessionId == C.AUDIO_SESSION_ID_UNSET) return
        loudness = runCatching {
            LoudnessEnhancer(audioSessionId).apply {
                setTargetGain(VOLUME_BOOST_MB)
                enabled = settings.volumeBoost
            }
        }.getOrNull()
    }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            AppSettings.KEY_SKIP_SILENCE -> {
                exoPlayer?.skipSilenceEnabled = settings.skipSilence
                session?.player?.let(::restartListening)
            }
            AppSettings.KEY_VOLUME_BOOST -> {
                val boost = settings.volumeBoost
                val effect = loudness
                if (effect != null) {
                    runCatching { effect.enabled = boost }
                } else if (boost) {
                    exoPlayer?.let { attachLoudness(it.audioSessionId) }
                }
            }
            AppSettings.KEY_SLEEP_SHAKE -> updateShakeListener()
        }
    }

    companion object {
        /** Whether the service is alive in this process: a saved "playing" means nothing without it. */
        @Volatile
        var isRunning = false
            private set

        private const val PROGRESS_SAVE_INTERVAL_MS = 5_000L
        private const val TICK_MS = 500L

        /** A jump bigger than this between ticks was a seek, not playback reaching the outro. */
        private const val OUTRO_CROSSING_WINDOW_MS = 3_000L

        private const val SHAKE_THRESHOLD_G = 2.5f
        private const val SHAKE_DEBOUNCE_MS = 1_500L

        /** +7 dB: lifts quiet, badly mastered episodes without clipping well-mastered ones much. */
        private const val VOLUME_BOOST_MB = 700
    }
}

/**
 * The player as the session's controllers see it. Makes "play" replay a finished episode instead of
 * doing nothing, and tells [onResume] when a paused one starts again. A Media3 [Player] ignores
 * `play()` / `setPlayWhenReady(true)` while in [Player.STATE_ENDED], so seek back to the start
 * first. Both entry points are overridden because the session, notification and app controls
 * reach the player through different ones.
 */
private class SessionPlayer(player: Player, private val onResume: (Player) -> Unit) : ForwardingPlayer(player) {
    override fun play() {
        restartIfEnded()
        val resuming = !playWhenReady
        super.play()
        // After it, so the seek counts as one while playing rather than the user's own choice.
        if (resuming) onResume(this)
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (playWhenReady) restartIfEnded()
        val resuming = playWhenReady && !getPlayWhenReady()
        super.setPlayWhenReady(playWhenReady)
        if (resuming) onResume(this)
    }

    private fun restartIfEnded() {
        if (playbackState == Player.STATE_ENDED && mediaItemCount > 0) seekToDefaultPosition()
    }
}
