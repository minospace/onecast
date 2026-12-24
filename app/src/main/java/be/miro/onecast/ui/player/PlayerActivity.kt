package be.miro.onecast.ui.player

import be.miro.onecast.ui.showMessage
import be.miro.onecast.ui.ExpressiveTheme
import be.miro.onecast.data.AppSettings
import be.miro.onecast.ui.DialogBuilder
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.TransitionDrawable
import android.net.Uri
import android.os.Bundle
import android.transition.ChangeBounds
import android.transition.ChangeImageTransform
import android.transition.ChangeTransform
import android.transition.Slide
import android.transition.TransitionSet
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.SeekBar
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.core.graphics.ColorUtils
import androidx.core.text.HtmlCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.Player
import androidx.palette.graphics.Palette
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import be.miro.onecast.R
import be.miro.onecast.data.Chapter
import be.miro.onecast.data.indexAt
import be.miro.onecast.databinding.ActivityPlayerBinding
import be.miro.onecast.playback.MediaItems
import be.miro.onecast.playback.SleepTimer
import be.miro.onecast.playback.VideoMode
import be.miro.onecast.ui.Format
import be.miro.onecast.ui.MediaActivity
import be.miro.onecast.ui.Material3
import be.miro.onecast.ui.queue.QueueSheet
import be.miro.onecast.ui.showUndo
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.CustomTarget
import com.bumptech.glide.request.target.Target
import com.bumptech.glide.request.transition.Transition
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import be.miro.onecast.ui.DesignTokens

/** Full-screen now-playing UI driven entirely by the shared MediaController. */
class PlayerActivity : MediaActivity() {

    private lateinit var binding: ActivityPlayerBinding
    private var userSeeking = false
    private var enterTransitionStarted = false
    private var loadedArtworkUri: String? = null

    /** The "Tint now playing" setting the background was last made with. */
    private var backgroundTinted: Boolean? = null

    private lateinit var sheet: PlayerSheet
    private var notesEpisodeId: Long? = null

    /** The loaded episode, when it has a transcript to open (read with the notes). */
    private var transcriptEpisodeId: Long? = null

    private var chapters: List<Chapter> = emptyList()
    private var chaptersEpisodeId: Long? = null
    private var currentChapterIndex = -1
    private var chapterAdapter: ChapterAdapter? = null
    private var chapterDialog: AlertDialog? = null

    /** What the screen currently shows, which lags [VideoMode] until the next [render]. */
    private var videoShowing = false
    private var videoAttached = false

    // The M3 slider's handle stays put: its track is drawn around it (see Material3.styleSlider).
    private val hideScrubThumb = Runnable {
        if (!Material3.isActive(this)) binding.playerSeekbar.thumb?.alpha = 0
    }

    /** The cover shape and wavy-progress settings as last applied ([applyNowPlayingStyle]). */
    private var appliedStyle: String? = null
    private var defaultTrack: Drawable? = null
    private var wavy: WavyProgress? = null

    /** What the play button last showed, so the M3 shape morph only runs on a change. */
    private var shownPlaying: Boolean? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setupTransitions()
        setContentView(binding.root)
        drawBehindSystemBars()

        // Hold the enter transition until the artwork is ready so it grows cleanly from the
        // mini-player; a fallback starts it anyway if the controller is slow to connect.
        postponeEnterTransition()
        binding.root.postDelayed({ beginEnterTransition() }, 300)

        binding.playerUpNext.setOnClickListener { QueueSheet.show(this) }
        setupSheet(savedInstanceState == null)
        binding.playerPlayPause.setOnClickListener { playerConnection.togglePlayPause() }
        binding.playerSkipBack.setOnClickListener { playerConnection.seekBack() }
        binding.playerSkipForward.setOnClickListener { playerConnection.seekForward() }
        binding.playerSpeed.setOnClickListener { cycleSpeed() }
        binding.playerMarkPlayed.setOnClickListener { togglePlayed() }
        binding.playerChapter.setOnClickListener { showChapterPicker() }
        binding.playerVideoToggle.setOnClickListener { toggleVideo() }
        binding.playerSleepTimer.setOnClickListener { showSleepTimerPicker() }
        // Tabular digits: the countdown changes every second and shouldn't jiggle the chip row.
        binding.playerSleepTimer.fontFeatureSettings = "tnum"
        binding.playerBookmarks.setOnClickListener {
            playerConnection.currentEpisodeId()?.let { BookmarkSheet.show(this, it) }
        }
        binding.playerTranscript.setOnClickListener {
            transcriptEpisodeId?.let { TranscriptSheet.show(this, it) }
        }
        // The service counts the timer down (and ends it); the chip shows where it's at.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                SleepTimer.state.collect { renderSleepTimer(it) }
            }
        }
        // Material 3 theme: connected button groups (pressing one widens it, its neighbours make room).
        Material3.buttonGroup(binding.playerSkipBack, binding.playerPlayPause, binding.playerSkipForward)
        Material3.connectedGroup(binding.playerSpeed, binding.playerMarkPlayed)
        Material3.connectedGroup(binding.playerSleepTimer, binding.playerUpNext, binding.playerBookmarks)

        Material3.styleSlider(binding.playerSeekbar)
        defaultTrack = binding.playerSeekbar.progressDrawable
        applyNowPlayingStyle()
        binding.playerSeekbar.thumb = binding.playerSeekbar.thumb?.mutate()
        binding.playerSeekbar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                binding.playerPosition.text = Format.clock(progress * 1000L)
                // TalkBack, a keyboard or a D-pad move the bar without a touch to start or stop
                // tracking, so seek straight away; a drag seeks once, when it's let go.
                if (!userSeeking) playerConnection.seekTo(progress * 1000L)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {
                userSeeking = true
                showScrubThumb()
            }

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                userSeeking = false
                playerConnection.seekTo(seekBar.progress * 1000L)
                scheduleHideScrubThumb()
            }
        })
        showScrubThumb()
        scheduleHideScrubThumb()

        playerConnection.onUpdate = { render() }
    }

    override fun onResume() {
        super.onResume()
        applyNowPlayingStyle()
        // Nothing to redo before the first artwork: render() tints with that.
        if (backgroundTinted != null && backgroundTinted != settings.tintNowPlaying) {
            applyDynamicBackground(loadedArtworkUri?.let(Uri::parse))
        }
    }

    /**
     * The settings' cover shape (Settings → "Now playing cover shape") and wavy progress bar. The
     * artwork is shaped by clipping the view itself, not the bitmap: a bitmap rounded before
     * `centerCrop` scales it loses its corners off-axis, letting the grey placeholder background
     * show around the picture, while the view keeps image, placeholder and elevation shadow on the
     * exact same shape. The wavy bar replaces only the seek bar's track; its handle is untouched.
     */
    private fun applyNowPlayingStyle() {
        val settings = AppSettings.create(this)
        val signature = settings.coverShape + "|" + settings.wavyProgress
        if (signature == appliedStyle) return
        appliedStyle = signature
        CoverShapes.apply(
            binding.playerArt,
            CoverShapes.resolve(settings.coverShape),
            DesignTokens.radiusArtworkLarge(this),
        )
        val seekBar = binding.playerSeekbar
        if (settings.wavyProgress) {
            val track = if (Material3.isActive(this)) {
                // M3 wavy indicator: active wave, a 6dp gap either side of the handle, straight
                // secondary-container track with a stop dot.
                LinearWavyDrawable(
                    this,
                    ExpressiveTheme.accent(this),
                    DesignTokens.color(this, R.attr.m3SecondaryContainer),
                    thicknessDp = 4f, amplitudeDp = 3f, wavelengthDp = 40f,
                    gapDp = 8f, stopIndicator = true,
                )
            } else {
                LinearWavyDrawable(
                    this,
                    ExpressiveTheme.accent(this),
                    DesignTokens.color(this, R.attr.appTrack),
                    thicknessDp = 4f, amplitudeDp = 3f, wavelengthDp = 40f,
                )
            }
            seekBar.progressDrawable = asProgressLayer(track)
            wavy = track
            shownWave = null
        } else {
            seekBar.progressDrawable = defaultTrack
            wavy = null
        }
    }

    /** What the wave was last told, so it's only told about a change. */
    private var shownWave: Boolean? = null

    /** Show the seekbar's scrub thumb and cancel any pending auto-hide. */
    private fun showScrubThumb() {
        binding.playerSeekbar.removeCallbacks(hideScrubThumb)
        binding.playerSeekbar.thumb?.alpha = 255
    }

    /** Hide the scrub thumb 2 seconds from now, unless scrubbing resumes first. */
    private fun scheduleHideScrubThumb() {
        binding.playerSeekbar.removeCallbacks(hideScrubThumb)
        binding.playerSeekbar.postDelayed(hideScrubThumb, 2000)
    }

    /**
     * Draw the artwork gradient full-bleed, behind the status and navigation bars, so it
     * reaches every edge. The background views take no insets; only [R.id.player_content] is
     * padded by the system-bar insets (added on top of its design padding) so the grabber
     * and controls stay clear of the bars.
     */
    private fun drawBehindSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        val content = binding.playerContent
        val baseLeft = content.paddingLeft
        val baseTop = content.paddingTop
        val baseRight = content.paddingRight
        val baseBottom = content.paddingBottom
        val info = binding.playerInfo
        ViewCompat.setOnApplyWindowInsetsListener(content) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(
                baseLeft + bars.left,
                baseTop + bars.top,
                baseRight + bars.right,
                baseBottom + bars.bottom,
            )
            // The notes sit outside the padded content (they're a sibling, parked off the bottom
            // edge), so they take the side and bottom insets themselves.
            val breath = (8 * resources.displayMetrics.density).toInt()
            info.setPadding(bars.left, 0, bars.right, bars.bottom + breath)
            insets
        }
    }

    /** Grow the artwork up out of the mini-player while the rest slides in from the bottom. */
    private fun setupTransitions() {
        // One UI's smooth standard easing curve.
        val easing = PathInterpolator(0.22f, 0.25f, 0f, 1f)
        val sharedElement = TransitionSet().apply {
            addTransition(ChangeBounds())
            addTransition(ChangeTransform())
            addTransition(ChangeImageTransform())
            duration = 320
            interpolator = easing
        }
        window.sharedElementEnterTransition = sharedElement
        window.sharedElementReturnTransition = sharedElement

        val slide = Slide(Gravity.BOTTOM).apply {
            duration = 300
            interpolator = easing
            excludeTarget(R.id.player_art, true)
            excludeTarget(android.R.id.statusBarBackground, true)
            excludeTarget(android.R.id.navigationBarBackground, true)
        }
        window.enterTransition = slide
        window.returnTransition = slide
    }

    /**
     * Hand the player's vertical gestures — scroll up anywhere to open the episode notes, drag down
     * to put them away or dismiss the player — to [PlayerSheet]. Back closes the notes before it
     * closes the player, so the artwork is back in place for the shared-element return transition.
     */
    private fun setupSheet(fresh: Boolean) {
        // Where the mini-player's artwork was when it opened this screen. Not after a recreate: a
        // rotation (say) has moved it since.
        val miniArt = intent.sourceBounds?.takeIf { fresh }
        sheet = PlayerSheet(binding, ArtFlight(binding.playerArt, miniArt)) {
            finish()
            overridePendingTransition(0, 0)
        }
        sheet.attach()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (sheet.collapse()) return
                // Step aside for one press so the default (finish with the return transition) runs.
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                isEnabled = true
            }
        })
    }

    private fun beginEnterTransition() {
        if (!enterTransitionStarted) {
            enterTransitionStarted = true
            startPostponedEnterTransition()
        }
    }

    private fun render() {
        val controller = playerConnection.controller ?: return
        if (controller.currentMediaItem == null) return

        val metadata = controller.mediaMetadata
        binding.playerTitle.text = metadata.title ?: ""
        binding.playerPodcast.text = metadata.artist ?: ""
        // Reflect the *intent* (playWhenReady), not isPlaying: during buffering isPlaying is still
        // false, so an isPlaying-driven icon stays on "play" after a tap and looks unresponsive,
        // prompting repeated taps. playWhenReady flips to "pause" the moment the tap registers.
        binding.playerPlayIcon.setImageResource(
            if (controller.playWhenReady) R.drawable.ic_pause_rounded else R.drawable.ic_play_rounded,
        )
        binding.playerPlayLabel.setText(if (controller.playWhenReady) R.string.action_pause else R.string.action_play)
        if (shownWave != controller.playWhenReady) {
            wavy?.setPlaying(controller.playWhenReady)
            shownWave = controller.playWhenReady
        }
        if (shownPlaying != controller.playWhenReady) {
            Material3.morphPlayButton(binding.playerPlayPause, controller.playWhenReady, animate = shownPlaying != null)
            shownPlaying = controller.playWhenReady
        }
        binding.playerPlayPause.contentDescription =
            getString(if (controller.playWhenReady) R.string.action_pause else R.string.action_play)
        binding.playerSpeed.text = formatSpeed(controller.playbackParameters.speed)

        // render() runs on every player tick (~2x/sec); only reload artwork when it actually
        // changes, otherwise begin the postponed enter transition straight away.
        val artworkUri = metadata.artworkUri?.toString()
        if (artworkUri != loadedArtworkUri) {
            loadedArtworkUri = artworkUri
            applyDynamicBackground(metadata.artworkUri)
            Glide.with(this)
                .load(metadata.artworkUri)
                .placeholder(R.drawable.bg_art_placeholder)
                .listener(object : RequestListener<Drawable> {
                    override fun onLoadFailed(
                        e: GlideException?,
                        model: Any?,
                        target: Target<Drawable>,
                        isFirstResource: Boolean,
                    ): Boolean {
                        binding.playerArt.post { beginEnterTransition() }
                        return false
                    }

                    override fun onResourceReady(
                        resource: Drawable,
                        model: Any,
                        target: Target<Drawable>?,
                        dataSource: DataSource,
                        isFirstResource: Boolean,
                    ): Boolean {
                        binding.playerArt.post { beginEnterTransition() }
                        return false
                    }
                })
                .into(binding.playerArt)
        } else {
            beginEnterTransition()
        }

        // Prefer the player's real duration; before the stream loads, fall back to the duration
        // carried in the media item so the bar reflects the saved position instead of snapping to 0.
        val duration = controller.duration.takeIf { it > 0 }
            ?: MediaItems.durationMs(controller.currentMediaItem).takeIf { it > 0 }
            ?: 0L
        binding.playerSeekbar.max = (duration / 1000).toInt()
        binding.playerDuration.text = Format.clock(duration)
        if (!userSeeking) {
            binding.playerSeekbar.progress = (controller.currentPosition / 1000).toInt()
            binding.playerPosition.text = Format.clock(controller.currentPosition)
        }

        updateChapters(MediaItems.episodeId(controller.currentMediaItem), controller.currentPosition)
        updateNotes(MediaItems.episodeId(controller.currentMediaItem))
        updateVideo(controller)
    }

    /** Fills the notes panel when the episode changes — it's the same read on every player tick. */
    private fun updateNotes(episodeId: Long?) {
        if (episodeId == notesEpisodeId) return
        notesEpisodeId = episodeId
        followPlayed(episodeId)
        binding.playerInfoScroll.scrollTo(0, 0)
        binding.playerInfoMeta.text = ""
        binding.playerInfoDescription.setText(R.string.episode_notes_empty)
        transcriptEpisodeId = null
        binding.playerTranscript.visibility = View.GONE
        if (episodeId == null) return
        lifecycleScope.launch {
            val episode = repository.getEpisode(episodeId)
            // The user may have skipped to another episode while this was loading.
            if (notesEpisodeId != episodeId || episode == null) return@launch
            if (episode.transcriptUrl != null) {
                transcriptEpisodeId = episodeId
                binding.playerTranscript.visibility = View.VISIBLE
            }
            binding.playerInfoMeta.text = listOf(
                Format.relativeDate(episode.pubDate),
                Format.durationLabel(episode.durationMs),
            ).filter { it.isNotBlank() }.joinToString(" · ")
            val notes = episode.description
                ?.let { HtmlCompat.fromHtml(it, HtmlCompat.FROM_HTML_MODE_COMPACT).trim() }
            if (notes.isNullOrBlank()) {
                binding.playerInfoDescription.setText(R.string.episode_notes_empty)
            } else {
                binding.playerInfoDescription.text = notes
            }
        }
    }

    // ── Video ──────────────────────────────────────────────────────────────

    /** Switch between watching and listening. Video is never on when an episode starts. */
    private fun toggleVideo() {
        val controller = playerConnection.controller ?: return
        if (!MediaItems.hasVideo(controller.currentMediaItem)) return
        val show = !VideoMode.isShowing
        playerConnection.setVideoShowing(show)
        // Without preloading, the picture has to be fetched before it can appear — say so rather
        // than leaving the user looking at a player that seems stuck.
        if (show && !settings.preloadVideo) {
            showMessage(this, R.string.video_loading)
        }
        render()
    }

    private fun updateVideo(controller: Player) {
        // The player fell back to audio because the video wouldn't decode — say so, once.
        if (VideoMode.consumeVideoFailure()) {
            showMessage(this, R.string.video_failed, long = true)
        }
        val hasVideo = MediaItems.hasVideo(controller.currentMediaItem)
        binding.playerVideoToggle.visibility = if (hasVideo) View.VISIBLE else View.GONE
        applyVideoUi(hasVideo && VideoMode.isShowing)
        // Keep the display awake only while a video is actually moving. Tied to "shown" alone, a
        // paused video left on the desk would hold the screen on until the battery ran out.
        // playWhenReady rather than isPlaying, so a brief rebuffer doesn't let the screen drop out.
        if (videoShowing && controller.playWhenReady && controller.playbackState != Player.STATE_ENDED) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        if (!videoShowing) return

        val size = controller.videoSize
        if (size.width > 0 && size.height > 0) {
            binding.playerVideoFrame.aspectRatio =
                size.width * size.pixelWidthHeightRatio / size.height
        }
        // Switching a stream to video re-buffers; the spinner keeps the black frame from reading
        // as a failure while that happens.
        binding.playerVideoProgress.visibility =
            if (controller.playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
    }

    /** Puts the picture where the artwork was (and hands the player the surface), or takes it away. */
    private fun applyVideoUi(show: Boolean) {
        if (show != videoShowing) {
            videoShowing = show
            binding.playerVideoFrame.visibility = if (show) View.VISIBLE else View.GONE
            // GONE, not INVISIBLE: the artwork's 300dp would otherwise push the video off-centre.
            binding.playerArt.visibility = if (show) View.GONE else View.VISIBLE
            binding.playerVideoToggle.setText(if (show) R.string.video_hide else R.string.video_show)
            binding.playerVideoToggle.setCompoundDrawablesRelativeWithIntrinsicBounds(
                if (show) R.drawable.ic_headphones else R.drawable.ic_video,
                0,
                0,
                0,
            )
            if (!show) binding.playerVideoProgress.visibility = View.GONE
        }
        if (show && !videoAttached && playerConnection.controller != null) {
            playerConnection.attachVideo(binding.playerVideo)
            videoAttached = true
        } else if (!show) {
            detachVideo()
        }
    }

    private fun detachVideo() {
        if (!videoAttached) return
        playerConnection.detachVideo(binding.playerVideo)
        videoAttached = false
    }

    override fun onStop() {
        // Hand the surface back before the connection releases the controller on STOP — the player
        // outlives this screen and mustn't be left drawing into a window that's gone.
        detachVideo()
        super.onStop()
    }

    /**
     * Tints the player background with a gradient derived from the current artwork's dominant
     * colour, fading down to the normal surface colour so the controls stay readable. Just the
     * surface colour when Settings → "Tint now playing with the cover" is off.
     */
    private fun applyDynamicBackground(artworkUri: Uri?) {
        val tint = settings.tintNowPlaying
        backgroundTinted = tint
        if (artworkUri == null || !tint) {
            crossfadeBackground(GradientDrawable().apply { setColor(surfaceColor()) })
            return
        }
        Glide.with(this)
            .asBitmap()
            .load(artworkUri)
            // Only a colour is wanted from this: a thumbnail is plenty, where the default target size
            // decodes the full-resolution cover (often 3000px, ~36 MB) on every episode change.
            .into(object : CustomTarget<Bitmap>(PALETTE_SIZE_PX, PALETTE_SIZE_PX) {
                override fun onResourceReady(resource: Bitmap, transition: Transition<in Bitmap>?) {
                    // Synchronous at this size (well under a millisecond), so the bitmap is never read
                    // after Glide has taken it back for reuse, as an async generate could.
                    val palette = Palette.from(resource).generate()
                    val base = surfaceColor()
                    val accent = palette.getVibrantColor(
                        palette.getDominantColor(palette.getMutedColor(base)),
                    )
                    crossfadeBackground(buildBackground(accent))
                }

                override fun onLoadCleared(placeholder: Drawable?) = Unit
            })
    }

    /** A vertical wash: muted artwork colour at the top fading to the surface near the controls. */
    private fun buildBackground(accent: Int): GradientDrawable {
        val base = surfaceColor()
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        // Pull the accent well toward the surface so it reads as a tint, not a solid fill.
        val top = ColorUtils.blendARGB(accent, base, if (night) 0.55f else 0.70f)
        return GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(top, ColorUtils.blendARGB(top, base, 0.6f), base),
        )
    }

    private fun crossfadeBackground(next: Drawable) {
        val view = binding.playerBackground
        val current = view.background
        if (current == null) {
            view.background = next
            return
        }
        view.background = TransitionDrawable(arrayOf(current, next)).apply {
            isCrossFadeEnabled = true
            startTransition(450)
        }
    }

    private fun surfaceColor(): Int {
        val value = android.util.TypedValue()
        theme.resolveAttribute(android.R.attr.colorBackground, value, true)
        return value.data
    }

    /** Loads chapters when the episode changes and tracks the active chapter as it plays. */
    private fun updateChapters(episodeId: Long?, positionMs: Long) {
        if (episodeId != chaptersEpisodeId) {
            chaptersEpisodeId = episodeId
            chapters = emptyList()
            currentChapterIndex = -1
            // A picker still open for the previous episode would seek this one to that episode's
            // chapter offsets.
            chapterDialog?.dismiss()
            chapterDialog = null
            chapterAdapter = null
            binding.playerChapter.visibility = android.view.View.GONE
            if (episodeId != null) loadChapters(episodeId)
            return
        }
        if (chapters.isEmpty()) return

        val index = chapters.indexAt(positionMs)
        if (index != currentChapterIndex) {
            currentChapterIndex = index
            binding.playerChapter.text = chapterLabel(index)
            chapterAdapter?.setCurrentIndex(index)
        }
    }

    private fun loadChapters(episodeId: Long) {
        lifecycleScope.launch {
            val loaded = repository.ensureChapters(episodeId)
            // The user may have skipped to another episode while this was loading.
            if (chaptersEpisodeId != episodeId) return@launch
            chapters = loaded
            currentChapterIndex = -1
            if (loaded.isEmpty()) {
                binding.playerChapter.visibility = android.view.View.GONE
            } else {
                binding.playerChapter.visibility = android.view.View.VISIBLE
                val position = playerConnection.controller?.currentPosition ?: 0L
                currentChapterIndex = loaded.indexAt(position)
                binding.playerChapter.text = chapterLabel(currentChapterIndex)
            }
        }
    }

    private fun chapterLabel(index: Int): String =
        chapters.getOrNull(index)?.title ?: getString(R.string.chapters)

    private fun showChapterPicker() {
        if (chapters.isEmpty()) return
        val recycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@PlayerActivity)
        }
        val dialog = DialogBuilder(this)
            .setTitle(R.string.chapters)
            .setView(recycler)
            .setNegativeButton(R.string.close, null)
            .setOnDismissListener { chapterAdapter = null; chapterDialog = null }
            .create()
        chapterDialog = dialog
        val adapter = ChapterAdapter(chapters, currentChapterIndex) { chapter ->
            playerConnection.seekTo(chapter.startMs)
            dialog.dismiss()
        }
        chapterAdapter = adapter
        recycler.adapter = adapter
        dialog.show()
        // Open scrolled to the chapter that's playing.
        currentChapterIndex.takeIf { it >= 0 }?.let { recycler.scrollToPosition(it) }
    }

    // ── Sleep timer ────────────────────────────────────────────────────────

    private fun renderSleepTimer(state: SleepTimer.State?) {
        val chip = binding.playerSleepTimer
        chip.text = when (state?.mode) {
            null -> getString(R.string.sleep_timer)
            is SleepTimer.Mode.Duration -> Format.clock(state.remainingMs)
            SleepTimer.Mode.EndOfEpisode -> getString(R.string.sleep_timer_end_of_episode)
            is SleepTimer.Mode.EndOfChapter -> getString(R.string.sleep_timer_end_of_chapter)
        }
        // Filled while a timer runs (Material 3 theme); the label says so too.
        chip.isSelected = state != null
        // "12:34" alone is a clock to a screen reader; say what it counts down to.
        chip.contentDescription = when (state?.mode) {
            is SleepTimer.Mode.Duration -> getString(R.string.sleep_timer_remaining, Format.clock(state.remainingMs))
            null -> null
            else -> getString(R.string.sleep_timer) + ", " + chip.text
        }
    }

    private fun showSleepTimerPicker() {
        val controller = playerConnection.controller
        val episodeId = MediaItems.episodeId(controller?.currentMediaItem)
        val options = mutableListOf<Pair<String, () -> Unit>>()
        if (SleepTimer.isActive) {
            options += getString(R.string.sleep_timer_off) to { SleepTimer.cancel() }
        }
        for (minutes in SLEEP_MINUTES) {
            options += getString(R.string.sleep_timer_minutes, minutes) to {
                SleepTimer.start(SleepTimer.Mode.Duration(minutes * 60_000L))
            }
        }
        // The end of the playing chapter is where the next one starts; in the last chapter that's
        // simply the end of the episode.
        val nextChapter = chapters.getOrNull(currentChapterIndex + 1)
        if (episodeId != null && currentChapterIndex >= 0) {
            options += getString(R.string.sleep_timer_end_of_chapter) to {
                SleepTimer.start(
                    if (nextChapter != null) SleepTimer.Mode.EndOfChapter(episodeId, nextChapter.startMs)
                    else SleepTimer.Mode.EndOfEpisode,
                )
            }
        }
        if (episodeId != null) {
            options += getString(R.string.sleep_timer_end_of_episode) to { SleepTimer.start(SleepTimer.Mode.EndOfEpisode) }
        }
        DialogBuilder(this)
            .setTitle(R.string.sleep_timer)
            .setItems(options.map { it.first }.toTypedArray()) { _, which -> options[which].second() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun cycleSpeed() {
        // The set of speeds is user-configurable in Settings; read it fresh so changes apply live.
        val speeds = settings.playbackSpeeds
        if (speeds.isEmpty()) return
        // Advance from the player's real current speed rather than a local index, so the chip
        // stays correct after reopening the player or a process restart.
        val current = playerConnection.controller?.playbackParameters?.speed ?: 1.0f
        val currentIndex = speeds.indexOfFirst { kotlin.math.abs(it - current) < 0.01f }
        val speed = speeds[(currentIndex + 1).mod(speeds.size)]
        playerConnection.setSpeed(speed)
        binding.playerSpeed.text = formatSpeed(speed)
    }

    private fun formatSpeed(speed: Float): String = "${speed}×"

    private var playedJob: Job? = null

    /** Keep the "mark as played" button showing whether the episode in the player is played. */
    private fun followPlayed(episodeId: Long?) {
        playedJob?.cancel()
        renderPlayed(false)
        if (episodeId == null) return
        playedJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                repository.observeEpisode(episodeId)
                    .map { it?.isPlayed == true }
                    .distinctUntilChanged()
                    .collect { renderPlayed(it) }
            }
        }
    }

    private fun renderPlayed(played: Boolean) {
        binding.playerMarkPlayed.isSelected = played
        binding.playerMarkPlayed.setImageResource(if (played) R.drawable.ic_check_circle else R.drawable.ic_check)
        binding.playerMarkPlayed.contentDescription =
            getString(if (played) R.string.mark_unplayed else R.string.mark_played)
    }

    /** Marks the episode played, or unplayed again when it already was. */
    private fun togglePlayed() {
        val episodeId = MediaItems.episodeId(playerConnection.controller?.currentMediaItem) ?: return
        lifecycleScope.launch {
            val before = repository.getEpisode(episodeId) ?: return@launch
            val played = !before.isPlayed
            repository.setPlayed(episodeId, played)
            showUndo(binding.root, getString(if (played) R.string.marked_played else R.string.marked_unplayed)) {
                lifecycleScope.launch {
                    repository.restorePlayedState(episodeId, before.isPlayed, before.positionMs)
                }
            }
        }
    }

    private companion object {
        /** Decode size for the artwork used only to pick the background tint. */
        const val PALETTE_SIZE_PX = 128

        val SLEEP_MINUTES = listOf(5, 10, 15, 30, 45, 60, 90)
    }
}
