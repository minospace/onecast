package be.miro.onecast.ui.player

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import be.miro.onecast.R
import be.miro.onecast.playback.MediaItems
import be.miro.onecast.playback.PlayerConnection
import com.bumptech.glide.Glide
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import be.miro.onecast.ui.ExpressiveTheme
import be.miro.onecast.ui.Material3
import com.bumptech.glide.load.resource.bitmap.CenterCrop
import be.miro.onecast.ui.DesignTokens
import be.miro.onecast.data.AppSettings

/** Persistent bottom mini-player; shows the currently loaded episode and a play/pause toggle. */
class MiniPlayerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {

    private val card: View
    private val art: ImageView
    private val title: TextView
    private val subtitle: TextView
    private val playPause: ImageButton
    private val skipForward: ImageButton
    private val progress: ProgressBar

    /** Material 3 theme: a pill on primary-container, round artwork ringed by the progress. */
    private val material3 = Material3.isActive(context)

    /** The cover shape and wavy-progress settings as last applied ([applyStyle]), and the wave. */
    private var appliedStyle: String? = null
    private var wavy: WavyProgress? = null

    /** The artwork view, exposed so the host can use it as a shared element into the full player. */
    val artView: ImageView get() = art

    /**
     * The artwork's bounds on screen, for the full player to fly its artwork back to when it's
     * dragged away (passed as the launch intent's source bounds).
     */
    fun artScreenBounds(): Rect {
        val location = IntArray(2).also { art.getLocationOnScreen(it) }
        return Rect(location[0], location[1], location[0] + art.width, location[1] + art.height)
    }

    private var loadedArtworkUri: String? = null

    init {
        orientation = VERTICAL
        // No background: the view floats over the list (ToolbarLayout `root`, gravity bottom), so
        // only the raised card should cover content, with the list scrolling past around it.
        LayoutInflater.from(context).inflate(R.layout.view_mini_player, this, true)
        card = findViewById(R.id.mini_card)
        art = findViewById(R.id.mini_art)
        title = findViewById(R.id.mini_title)
        subtitle = findViewById(R.id.mini_subtitle)
        playPause = findViewById(R.id.mini_play_pause)
        skipForward = findViewById(R.id.mini_skip_forward)
        progress = findViewById(R.id.mini_progress)
        if (material3) styleMaterial3()
        visibility = GONE
        // Runs on every layout, including the first one after GONE → VISIBLE (the size may equal
        // the stale pre-GONE size); updateReservedSpace() is a no-op when nothing changed.
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateReservedSpace() }
    }

    private fun styleMaterial3() {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        card.setBackgroundResource(R.drawable.m3_mini_player)
        card.setPadding(dp(6), dp(6), dp(8), dp(6))
        progress.visibility = GONE
        val onContainer = ContextCompat.getColor(context, R.color.m3_on_primary_container)
        title.setTextColor(onContainer)
        subtitle.setTextColor(onContainer)
        subtitle.alpha = 0.8f
        val frame = findViewById<FrameLayout>(R.id.mini_art_frame)
        frame.layoutParams = frame.layoutParams.apply {
            width = dp(56)
            height = dp(56)
        }
        frame.setPadding(dp(6), dp(6), dp(6), dp(6))
    }

    /**
     * The settings' cover shape and wavy progress (re-checked on every refresh, so a change in
     * Settings shows on return). The artwork is shaped by clipping the view, not the bitmap, so the
     * placeholder takes the shape too. Under M3 the progress ring around it follows the same shape;
     * in One UI the bar under the card turns wavy.
     */
    private fun applyStyle() {
        val settings = AppSettings.create(context)
        val signature = settings.coverShape + "|" + settings.wavyProgress
        if (signature == appliedStyle) return
        appliedStyle = signature
        val shape = CoverShapes.resolve(settings.coverShape, if (material3) CoverShape.CIRCLE else null)
        // Concentric with the card: its 18dp radius (radius-md) minus the 6dp padding leaves the
        // 12dp thumbnail radius (radius-sm), which also matches the placeholder drawable.
        CoverShapes.apply(art, shape, DesignTokens.radiusSm(context))
        val density = resources.displayMetrics.density
        if (material3) {
            val onContainer = ContextCompat.getColor(context, R.color.m3_on_primary_container)
            val ring = OutlineProgressDrawable(
                context,
                ColorUtils.setAlphaComponent(onContainer, 0x33),
                ExpressiveTheme.accent(context),
                shape,
                settings.wavyProgress,
            )
            findViewById<FrameLayout>(R.id.mini_art_frame).background = ring
            wavy = ring.takeIf { settings.wavyProgress }
        } else if (settings.wavyProgress) {
            val bar = LinearWavyDrawable(
                context,
                ExpressiveTheme.accent(context),
                DesignTokens.color(context, R.attr.appTrack),
                thicknessDp = 4f,
                amplitudeDp = 2f,
                wavelengthDp = 24f,
            )
            progress.progressDrawable = asProgressLayer(bar)
            // Room for the wave, with the bar's centre line where the straight one's was.
            progress.layoutParams = (progress.layoutParams as MarginLayoutParams).apply {
                height = (8 * density).toInt()
                topMargin = (8 * density).toInt()
            }
            wavy = bar
        } else {
            progress.progressDrawable = ContextCompat.getDrawable(context, R.drawable.mini_progress)
            progress.layoutParams = (progress.layoutParams as MarginLayoutParams).apply {
                height = (4 * density).toInt()
                topMargin = (10 * density).toInt()
            }
            wavy = null
        }
    }

    private var spaceTarget: View? = null
    private var spaceBase = 0

    /** Further room the list keeps clear below its content, mini-player or not (the M3 home FAB). */
    var extraSpace = 0
        set(value) {
            field = value
            updateReservedSpace()
        }

    /**
     * The mini-player floats over [list] instead of shrinking it, so pad the list's bottom by the
     * player's height while it's showing — the last row can still scroll clear of the card. The
     * list must use `clipToPadding="false"` so rows pass behind the player.
     */
    fun reserveSpaceIn(list: View) {
        spaceTarget = list
        spaceBase = list.paddingBottom
        updateReservedSpace()
    }

    private fun updateReservedSpace() {
        val target = spaceTarget ?: return
        val bottom = extraSpace + if (visibility == VISIBLE && height > 0) {
            height + resources.getDimensionPixelSize(R.dimen.gutter)
        } else {
            spaceBase
        }
        if (target.paddingBottom != bottom) {
            target.setPadding(target.paddingLeft, target.paddingTop, target.paddingRight, bottom)
        }
    }

    /** Wire click handlers once. The hosting activity drives [refresh] from its update callback. */
    fun bind(connection: PlayerConnection, onOpenPlayer: () -> Unit) {
        playPause.setOnClickListener { connection.togglePlayPause() }
        skipForward.setOnClickListener { connection.seekForward() }
        card.setOnClickListener { onOpenPlayer() }
    }

    fun refresh(connection: PlayerConnection) {
        val c = connection.controller
        val item = c?.currentMediaItem
        if (c == null || item == null) {
            visibility = GONE
            updateReservedSpace()
            return
        }
        if (visibility != View.VISIBLE) {
            // First appearance: slide the card up and fade it in instead of snapping into place.
            visibility = View.VISIBLE
            card.alpha = 0f
            card.translationY = card.height.takeIf { it > 0 }?.toFloat()
                ?: (resources.displayMetrics.density * 64f)
            card.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(260)
                .setInterpolator(PathInterpolator(0.22f, 0.25f, 0f, 1f))
                .start()
        }
        applyStyle()
        wavy?.setPlaying(c.playWhenReady)
        val md = c.mediaMetadata
        title.text = md.title ?: ""
        subtitle.text = md.artist ?: ""
        // Use playWhenReady (intent), not isPlaying, so the icon flips immediately on tap even while
        // the stream is still buffering — otherwise it looks unresponsive and invites repeated taps.
        playPause.setImageResource(
            if (c.playWhenReady) R.drawable.ic_pause_rounded else R.drawable.ic_play_rounded,
        )
        playPause.contentDescription = context.getString(
            if (c.playWhenReady) R.string.action_pause else R.string.action_play,
        )
        // Before the stream loads the player's duration is unknown; fall back to the duration carried
        // in the media item so the bar shows the saved position instead of snapping to the start.
        val duration = c.duration.takeIf { it > 0 } ?: MediaItems.durationMs(item)
        progress.progress = if (duration > 0) ((c.currentPosition * 1000) / duration).toInt() else 0
        (findViewById<FrameLayout>(R.id.mini_art_frame).background as? OutlineProgressDrawable)
            ?.level = progress.progress * 10
        // refresh() runs on every player tick (~2x/sec); only reload artwork when it changes.
        val artworkUri = md.artworkUri?.toString()
        if (artworkUri != loadedArtworkUri) {
            loadedArtworkUri = artworkUri
            // Square: the view itself is clipped to the cover shape (applyStyle).
            Glide.with(art)
                .load(md.artworkUri)
                .transform(CenterCrop())
                .placeholder(R.drawable.bg_art_placeholder)
                .into(art)
        }
    }
}
