package be.miro.onecast.ui.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View
import android.view.ViewOutlineProvider
import be.miro.onecast.R
import be.miro.onecast.ui.Material3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sin

/**
 * The shapes the now-playing cover can take (Settings → "Now playing cover shape"), after the
 * design system's ShapedImage: approximations of the Material 3 Expressive shape library, not its
 * official paths. "Default" isn't one of them: it's the theme's own shape (a rounded square, or the
 * M3 mini-player's circle), see [CoverShapes.resolve].
 */
enum class CoverShape(val key: String) {
    CIRCLE("circle"),
    SQUIRCLE("squircle"),
    COOKIE_9("cookie9"),
    COOKIE_12("cookie12"),
    FLOWER("flower"),
    CLOVER("clover");

    /**
     * The outline in unit space (x and y in -1..1, filling the box), as x/y pairs, starting at 12
     * o'clock and running clockwise — the progress ring that follows it starts there too.
     */
    private val points: FloatArray by lazy {
        val out = FloatArray(SAMPLES * 2)
        for (i in 0 until SAMPLES) {
            val phi = 2.0 * PI * i / SAMPLES // from the top, clockwise
            val theta = phi - PI / 2
            val x: Double
            val y: Double
            if (this == SQUIRCLE) {
                // Superellipse |x|^4 + |y|^4 = 1.
                val c = cos(theta)
                val s = sin(theta)
                x = sign(c) * abs(c).pow(0.5)
                y = sign(s) * abs(s).pow(0.5)
            } else {
                val r = radius(phi) / maxRadius
                x = r * cos(theta)
                y = r * sin(theta)
            }
            out[i * 2] = x.toFloat()
            out[i * 2 + 1] = y.toFloat()
        }
        out
    }

    /**
     * The radius of the largest circle around the centre that fits inside the shape, as a fraction
     * of the half-size: where the shadow is cast from for the lobed shapes (see [CoverShapes]).
     */
    val innerRadius: Float by lazy {
        (0 until points.size / 2).minOf { kotlin.math.hypot(points[it * 2], points[it * 2 + 1]) }
    }

    /** Distance from the centre at angle [phi] (0 = top), a lobe always pointing straight up. */
    private fun radius(phi: Double): Double = when (this) {
        CIRCLE, SQUIRCLE -> 1.0
        COOKIE_9 -> 1.0 + 0.075 * cos(9 * phi)
        COOKIE_12 -> 1.0 + 0.055 * cos(12 * phi)
        FLOWER -> 0.74 + 0.26 * abs(cos(4 * phi)).pow(0.8)
        CLOVER -> 0.66 + 0.34 * abs(cos(2 * phi)).pow(0.6)
    }

    private val maxRadius: Double
        get() = when (this) {
            COOKIE_9 -> 1.075
            COOKIE_12 -> 1.055
            else -> 1.0
        }

    /** The shape filling a [width] × [height] box, [inset] in from its edges, into [out]. */
    fun path(width: Float, height: Float, out: Path, inset: Float = 0f): Path {
        out.reset()
        val cx = width / 2
        val cy = height / 2
        val rx = cx - inset
        val ry = cy - inset
        for (i in 0 until SAMPLES) {
            val x = cx + points[i * 2] * rx
            val y = cy + points[i * 2 + 1] * ry
            if (i == 0) out.moveTo(x, y) else out.lineTo(x, y)
        }
        out.close()
        return out
    }

    companion object {
        private const val SAMPLES = 288

        fun fromKey(key: String?): CoverShape? = entries.firstOrNull { it.key == key }
    }
}

/** Puts a [CoverShape] on an artwork view. */
object CoverShapes {

    /** The setting value for the theme's own shape. */
    const val DEFAULT = "default"

    /**
     * The shape the cover takes for setting [key]: the chosen one, else [themeDefault] (null = a
     * rounded square).
     */
    fun resolve(key: String?, themeDefault: CoverShape? = null): CoverShape? =
        CoverShape.fromKey(key) ?: themeDefault

    /** The theme's own shape for the mini-player's cover: a circle under M3, else a rounded square. */
    fun miniPlayerDefault(context: Context): CoverShape? =
        if (Material3.isActive(context)) CoverShape.CIRCLE else null

    /** The shape last given to [view] by [apply], or null for a rounded square. */
    fun shapeOf(view: View): CoverShape? = view.getTag(R.id.cover_shape) as? CoverShape

    /**
     * Give [view] (image, placeholder background and shadow alike) [shape], or round its corners by
     * [radius] when it's null. A circle and a rounded square clip by the view's outline; the other
     * shapes can't (an outline only clips to a path from Android 13), so the view draws into its own
     * layer and a [ShapeMask] foreground clears everything outside the shape, with smooth edges.
     */
    fun apply(view: View, shape: CoverShape?, radius: Float) {
        view.setTag(R.id.cover_shape, shape)
        when (shape) {
            null, CoverShape.CIRCLE -> {
                view.foreground = null
                view.setLayerType(View.LAYER_TYPE_NONE, null)
                view.outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, outline: Outline) {
                        if (shape == null) outline.setRoundRect(0, 0, v.width, v.height, radius)
                        else outline.setOval(0, 0, v.width, v.height)
                    }
                }
                view.clipToOutline = true
            }
            else -> {
                view.foreground = ShapeMask(shape)
                view.setLayerType(View.LAYER_TYPE_HARDWARE, null)
                view.outlineProvider = ShapeOutline(shape)
                view.clipToOutline = false
            }
        }
        view.invalidateOutline()
        view.invalidate()
    }

    /**
     * The shadow's outline. A shadow cast by a concave path is far too slow to draw (every frame,
     * while the artwork changes size flying into the player), and the convex hull would show as a
     * grey polygon in the notches. So a lobed shape casts its shadow from the largest circle inside
     * it: right at the notches, hidden under the lobes. A squircle is convex and casts its own.
     */
    private class ShapeOutline(private val shape: CoverShape) : ViewOutlineProvider() {
        private val path = Path()

        override fun getOutline(view: View, outline: Outline) {
            val w = view.width
            val h = view.height
            if (w == 0 || h == 0) return
            if (shape == CoverShape.SQUIRCLE) {
                shape.path(w.toFloat(), h.toFloat(), path)
                @Suppress("DEPRECATION")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) outline.setPath(path) else outline.setConvexPath(path)
            } else {
                val dx = (w / 2f * (1f - shape.innerRadius)).toInt()
                val dy = (h / 2f * (1f - shape.innerRadius)).toInt()
                outline.setOval(dx, dy, w - dx, h - dy)
            }
        }
    }

    /**
     * Clears everything outside the shape. Drawn last (a foreground) into the view's own layer, so
     * it cuts the view's own pixels rather than the window behind it.
     */
    class ShapeMask(private val shape: CoverShape) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        }
        private val path = Path()

        override fun onBoundsChange(bounds: Rect) {
            shape.path(bounds.width().toFloat(), bounds.height().toFloat(), path)
            path.offset(bounds.left.toFloat(), bounds.top.toFloat())
            path.fillType = Path.FillType.INVERSE_WINDING
        }

        override fun draw(canvas: Canvas) {
            if (!bounds.isEmpty) canvas.drawPath(path, paint)
        }

        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
