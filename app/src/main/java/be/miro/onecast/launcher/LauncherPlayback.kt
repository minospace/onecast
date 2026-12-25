package be.miro.onecast.launcher

import android.content.ComponentName
import android.content.Context
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import be.miro.onecast.OnecastApp
import be.miro.onecast.appSettings
import be.miro.onecast.playback.MediaItems
import be.miro.onecast.playback.PlaybackService
import be.miro.onecast.playback.VideoMode
import be.miro.onecast.podcastRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** What the buttons in the launcher do (see [LauncherProvider]). Each returns whether it worked. */
internal object LauncherPlayback {

    /** Starts an episode where it was left, as tapping it in the app and pressing play would. */
    suspend fun play(context: Context, episodeId: Long): Boolean {
        val repository = context.podcastRepository
        val episode = repository.getEpisode(episodeId) ?: return false
        val podcast = repository.getPodcast(episode.podcastId)
        val settings = context.appSettings
        val started = withPlayer(context) { player ->
            // Already loaded: carry on from where it is, the saved position is seconds behind.
            if (MediaItems.episodeId(player.currentMediaItem) != episodeId) {
                val startAt = if (episode.isPlayed) 0L else episode.positionMs
                VideoMode.load(player, episode, podcast, startAt, settings.preloadVideo)
            }
            player.play()
        }
        if (started) repository.onEpisodeStarted(episodeId, settings.autoQueueNewer)
        return started
    }

    /** The episode left halfway, or else the one on top of the podcast's list. */
    suspend fun playPodcast(context: Context, podcastId: Long): Boolean {
        val repository = context.podcastRepository
        val episode = repository.getPodcast(podcastId)?.let { repository.firstEpisodeToPlay(it) } ?: return false
        return play(context, episode.id)
    }

    suspend fun toggle(context: Context): Boolean = withPlayer(context) { if (it.isPlaying) it.pause() else it.play() }

    /** By the amount in Settings, like the button in the app. */
    suspend fun forward(context: Context): Boolean = withPlayer(context) { player ->
        val target = player.currentPosition + context.appSettings.forwardSeconds * 1000L
        player.seekTo(if (player.duration > 0) target.coerceAtMost(player.duration) else target)
    }

    private suspend fun withPlayer(context: Context, action: (MediaController) -> Unit): Boolean = withContext(Dispatchers.Main) {
        val app = context.applicationContext
        val controller = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { connect(app) } ?: return@withContext false
        action(controller)
        // Commands still waiting for their turn are dropped with the controller, and starting an
        // episode takes a few of them.
        (app as OnecastApp).appScope.launch {
            delay(LINGER_MS)
            controller.release()
        }
        true
    }

    private suspend fun connect(app: Context): MediaController? = suspendCancellableCoroutine { waiting ->
        val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
        val future = MediaController.Builder(app, token).buildAsync()
        future.addListener(
            { if (waiting.isActive) waiting.resume(runCatching { future.get() }.getOrNull()) },
            ContextCompat.getMainExecutor(app),
        )
        waiting.invokeOnCancellation { MediaController.releaseFuture(future) }
    }

    private const val CONNECT_TIMEOUT_MS = 4_000L
    private const val LINGER_MS = 5_000L
}
