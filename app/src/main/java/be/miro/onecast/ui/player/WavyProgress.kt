package be.miro.onecast.ui.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.os.SystemClock
import androidx.annotation.ColorInt
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Playback progress drawn as the Material 3 Expressive wavy indicator (Settings → "Wavy progress
 * bar"): the played part is a wave, the rest a straight track. The wave travels while the episode
 * plays and smooths out flat when it's paused, so the bar says the state by its shape too.
 *
 * Progress is the drawable's level (0–10000), so these sit inside a progress bar or seek bar as its
 * `progress` layer ([asProgressLayer]) and the bar drives them like any other progress drawable.
 */
interface WavyProgress {
    /** Whether the episode is playing: the wave moves while it is, and flattens when it isn't. */
    fun setPlaying(playing: Boolean)
}

/** Wrap [drawable] as a progress bar's `progress` layer, so the bar sets its level. */
fun asProgressLayer(drawable: Drawable): LayerDrawable =
    LayerDrawable(arrayOf(drawable)).apply { setId(0, android.R.id.progress) }

/** The wave's height over time: grows in when playback starts, eases flat when it stops. */
private class WaveMotion(private val maxAmplitude: Float) {
    private var from = 0f
    private var to = 0f
    private var start = 0L
    private var playing = false

    fun setPlaying(value: Boolean) {
        if (value == playing) return
        val now = SystemClock.uptimeMillis()
        from = amplitude(now)
        to = if (value) maxAmplitude else 0f
        start = now
        playing = value
    }

    fun amplitude(now: Long): Float {
        val t = ((now - start) / AMPLITUDE_MS.toFloat()).coerceIn(0f, 1f)
        val eased = 1f - (1f - t) * (1f - t) * (1f - t)
        return from + (to - from) * eased
    }

    /** Where the wave is in its cycle: one wavelength forward every [PERIOD_MS]. */
    fun phase(now: Long): Float = (now % PERIOD_MS) / PERIOD_MS.toFloat() * TWO_PI

    /** Whether the next frame differs from this one. */
    fun animating(now: Long): Boolean = playing || now - start < AMPLITUDE_MS

    companion object {
        const val AMPLITUDE_MS = 500L
        const val PERIOD_MS = 1600L
        const val TWO_PI = (2 * PI).toFloat()
    }
}

/**
 * A straight bar with a wavy played part: the full player's seek bar and One UI's mini-player bar.
 * [gapDp] keeps the two parts apart around the position (the M3 slider's handle sits there);
 * [stopIndicator] dots the end of the track, as the M3 slider does.
 */
class LinearWavyDrawable(
    context: Context,
    @ColorInt active: Int,
    @ColorInt inactive: Int,
    thicknessDp: Float,
    amplitudeDp: Float,
    wavelengthDp: Float,
    gapDp: Float = 0f,
    private val stopIndicator: Boolean = false,
) : Drawable(), WavyProgress {
    private val density = context.resources.displayMetrics.density
    private val thickness = thicknessDp * density
    private val amplitude = amplitudeDp * density
    private val wavelength = wavelengthDp * density
    private val gap = gapDp * density
    private val step = 1.5f * density
    private val wave = WaveMotion(amplitude)
    private val activePaint = stroke(active)
    private val inactivePaint = stroke(inactive)
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = active }
    private val path = Path()

    private fun stroke(@ColorInt color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = thickness
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        this.color = color
    }

    override fun setPlaying(playing: Boolean) {
        wave.setPlaying(playing)
        invalidateSelf()
    }

    override fun onLevelChange(level: Int): Boolean {
        invalidateSelf()
        return true
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val half = thickness / 2
        val cy = b.exactCenterY()
        val left = b.left + half
        val right = b.right - half
        val x = b.left + b.width() * (level / 10000f)
        val activeEnd = if (gap > 0f) x - gap - half else x
        val inactiveStart = if (gap > 0f) x + gap + half else x

        if (inactiveStart < right) canvas.drawLine(inactiveStart.coerceAtLeast(left), cy, right, cy, inactivePaint)
        if (stopIndicator && right > inactiveStart + half) canvas.drawCircle(right, cy, half / 2, dotPaint)

        val now = SystemClock.uptimeMillis()
        if (activeEnd > left) {
            val amp = wave.amplitude(now)
            if (amp < 0.5f) {
                canvas.drawLine(left, cy, activeEnd, cy, activePaint)
            } else {
                val phase = wave.phase(now)
                path.reset()
                var px = left
                path.moveTo(px, cy + amp * sin(-phase))
                while (px < activeEnd) {
                    px = (px + step).coerceAtMost(activeEnd)
                    path.lineTo(px, cy + amp * sin((px - left) / wavelength * WaveMotion.TWO_PI - phase))
                }
                canvas.drawPath(path, activePaint)
            }
        }
        if (wave.animating(now)) invalidateSelf()
    }

    override fun getIntrinsicHeight(): Int = (thickness + 2 * amplitude).toInt() + 1
    override fun setAlpha(alpha: Int) {
        activePaint.alpha = alpha
        inactivePaint.alpha = alpha
        dotPaint.alpha = alpha
    }
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * Progress drawn around the artwork, following its outline from 12 o'clock clockwise: the Material
 * 3 mini-player's ring. [shape] is the artwork's shape (null: a circle); with [wavy] the played part
 * ripples in and out across the outline.
 */
class OutlineProgressDrawable(
    context: Context,
    @ColorInt track: Int,
    @ColorInt progress: Int,
    private val shape: CoverShape?,
    wavy: Boolean,
) : Drawable(), WavyProgress {
    private val density = context.resources.displayMetrics.density
    private val stroke = 3f * density
    private val amplitude = if (wavy) 1.5f * density else 0f
    private val wavelength = 16f * density
    private val wave = if (wavy) WaveMotion(amplitude) else null
    private val trackPaint = stroke(track)
    private val progressPaint = stroke(progress)
    private val path = Path()

    // The outline resampled at even spacing: positions and the outward direction at each.
    private var xs = FloatArray(0)
    private var ys = FloatArray(0)
    private var nx = FloatArray(0)
    private var ny = FloatArray(0)
    private var spacing = 0f

    private fun stroke(@ColorInt color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = stroke
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        this.color = color
    }

    override fun setPlaying(playing: Boolean) {
        wave?.setPlaying(playing)
        invalidateSelf()
    }

    override fun onLevelChange(level: Int): Boolean {
        invalidateSelf()
        return true
    }

    override fun onBoundsChange(bounds: Rect) {
        if (bounds.isEmpty) return
        // Inset so the stroke, wave included, stays inside the frame.
        val outline = (shape ?: CoverShape.CIRCLE)
            .path(bounds.width().toFloat(), bounds.height().toFloat(), Path(), stroke / 2 + amplitude)
        outline.offset(bounds.left.toFloat(), bounds.top.toFloat())
        val measure = PathMeasure(outline, true)
        val length = measure.length
        val count = (length / (1.5f * density)).toInt().coerceAtLeast(16)
        spacing = length / count
        xs = FloatArray(count + 1)
        ys = FloatArray(count + 1)
        nx = FloatArray(count + 1)
        ny = FloatArray(count + 1)
        val pos = FloatArray(2)
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        for (i in 0..count) {
            measure.getPosTan((i * spacing).coerceAtMost(length), pos, null)
            xs[i] = pos[0]
            ys[i] = pos[1]
            // Outward from the centre: for these round-ish shapes close enough to the normal.
            val dx = pos[0] - cx
            val dy = pos[1] - cy
            val d = hypot(dx, dy).takeIf { it > 0f } ?: 1f
            nx[i] = dx / d
            ny[i] = dy / d
        }
    }

    override fun draw(canvas: Canvas) {
        val count = xs.size - 1
        if (count <= 0) return
        val end = (count * (level / 10000f)).toInt().coerceIn(0, count)
        if (end < count) {
            path.reset()
            path.moveTo(xs[end], ys[end])
            for (i in end + 1..count) path.lineTo(xs[i], ys[i])
            canvas.drawPath(path, trackPaint)
        }
        val now = SystemClock.uptimeMillis()
        if (end > 0) {
            val amp = wave?.amplitude(now) ?: 0f
            val phase = wave?.phase(now) ?: 0f
            path.reset()
            for (i in 0..end) {
                val offset = if (amp > 0f) amp * sin(i * spacing / wavelength * WaveMotion.TWO_PI - phase) else 0f
                val x = xs[i] + nx[i] * offset
                val y = ys[i] + ny[i] * offset
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            canvas.drawPath(path, progressPaint)
        }
        if (wave?.animating(now) == true) invalidateSelf()
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
