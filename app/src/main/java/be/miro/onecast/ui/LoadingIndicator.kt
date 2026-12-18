package be.miro.onecast.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.os.SystemClock
import androidx.annotation.ColorInt
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The Material 3 Expressive loading indicator: a shape that keeps morphing into the next one while
 * it turns, for short waits (search, a transcript, video buffering) and pull-to-refresh. Like the
 * design system's LoadingIndicator it approximates the official seven-shape sequence (soft burst,
 * cookie, pentagon, pill, sunny, four-leaf cookie, oval): every shape is a radius around the centre,
 * so one morphs into the next by blending radii.
 *
 * [containerColor] draws it "contained", on a disc (pull-to-refresh); null draws the bare shape.
 * It's an [Animatable], so a ProgressBar given it as its indeterminate drawable starts and stops it
 * with the bar's visibility. [pull], when set, poses it while it isn't running: 0..1 of the way to
 * the refresh trigger turns it, so it follows the finger before the refresh starts.
 */
class LoadingIndicatorDrawable(
    context: Context,
    @ColorInt color: Int,
    @ColorInt private val containerColor: Int? = null,
) : Drawable(), Animatable {
    private val size = (48 * context.resources.displayMetrics.density).toInt()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private val containerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = containerColor ?: 0 }
    private val path = Path()
    private var running = false
    private var startTime = 0L

    var pull: (() -> Float)? = null

    /** Whether it's drawn on a disc (its own [containerColor], or one behind it). */
    var onDisc = containerColor != null

    /** When set, whether it should be running, checked on every frame (pull-to-refresh's state). */
    var follow: (() -> Boolean)? = null

    /** When set, the alpha to draw at, checked on every frame (pull-to-refresh fades it in). */
    var alphaSource: (() -> Int)? = null

    override fun start() {
        if (running) return
        running = true
        startTime = SystemClock.uptimeMillis()
        invalidateSelf()
    }

    override fun stop() {
        running = false
        invalidateSelf()
    }

    override fun isRunning(): Boolean = running

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        follow?.invoke()?.let { want ->
            if (want && !running) start() else if (!want) running = false
        }
        alphaSource?.invoke()?.let { a ->
            paint.alpha = a
            containerPaint.alpha = a
        }
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val half = minOf(b.width(), b.height()) / 2f
        if (containerColor != null) canvas.drawCircle(cx, cy, half, containerPaint)
        // A 38dp indicator in its 48dp box; on a disc (its own, or pull-to-refresh's) a little
        // smaller, so it keeps clear of the edge while it turns.
        val radius = half * if (onDisc) 0.66f else 38f / 48f

        val from: Int
        val to: Int
        val morph: Float
        val angle: Double
        if (running) {
            val t = SystemClock.uptimeMillis() - startTime
            val step = t / MORPH_MS
            val frac = (t % MORPH_MS) / MORPH_MS.toFloat()
            // Each morph settles fast and then rests: emphasized-decelerate-like.
            morph = 1f - (1f - frac) * (1f - frac) * (1f - frac)
            from = (step % SHAPES).toInt()
            to = ((step + 1) % SHAPES).toInt()
            // A steady turn, plus a quarter turn thrown in with every morph.
            angle = t * SPIN_PER_MS + (step + morph) * PI / 2
        } else {
            from = 0
            to = 0
            morph = 0f
            angle = (pull?.invoke() ?: 0f).coerceIn(0f, 1.5f) * PI
        }

        path.reset()
        for (i in 0 until SAMPLES) {
            val phi = 2.0 * PI * i / SAMPLES
            val r = shapeRadius(from, phi) * (1 - morph) + shapeRadius(to, phi) * morph
            val theta = phi + angle - PI / 2
            val x = cx + (r * radius * cos(theta)).toFloat()
            val y = cy + (r * radius * sin(theta)).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        canvas.drawPath(path, paint)

        if (running) invalidateSelf()
    }

    override fun getIntrinsicWidth(): Int = size
    override fun getIntrinsicHeight(): Int = size

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        containerPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) = Unit

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    private companion object {
        const val SHAPES = 7
        const val SAMPLES = 120
        const val MORPH_MS = 650L
        const val SPIN_PER_MS = 2 * PI / 4000

        /** Shape [index]'s radius at angle [phi], 1 at its farthest point. */
        fun shapeRadius(index: Int, phi: Double): Double = when (index) {
            0 -> (1 + 0.10 * cos(10 * phi)) / 1.10 // soft burst
            1 -> (1 + 0.08 * cos(9 * phi)) / 1.08 // cookie
            2 -> (1 + 0.11 * cos(5 * phi)) / 1.11 // pentagon
            3 -> ellipse(phi, 0.62) // pill
            4 -> (1 + 0.06 * cos(8 * phi)) / 1.06 // sunny
            5 -> (1 + 0.15 * cos(4 * phi)) / 1.15 // four-leaf cookie
            else -> ellipse(phi, 0.82) // oval
        }

        /** An ellipse 1 tall and [b] wide (it turns, so which way doesn't matter). */
        fun ellipse(phi: Double, b: Double): Double {
            val c = cos(phi)
            val s = sin(phi)
            return b / sqrt(b * b * c * c + s * s)
        }
    }
}
