package be.miro.onecast.ui

import android.animation.ValueAnimator
import android.app.Activity
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.SeekBar
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat
import be.miro.onecast.R

/**
 * The Material 3 theme's components that can't be expressed as a style alone (most of them are:
 * see `Onecast.Material3.*` in styles.xml, picked through the `?attr/onecast…Style` attributes).
 * Every function is a no-op unless the Material 3 theme is on, so call sites stay unconditional.
 */
object Material3 {

    fun isActive(context: Context): Boolean = ExpressiveTheme.isMaterial3(context)

    /**
     * The M3 Expressive slider on [seekBar]: a 16dp track, primary up to the handle and
     * secondary-container after it, a 4dp-wide 44dp-tall handle with a 6dp gap on either side, and
     * a stop indicator at the end. SESL's seek bar keeps working underneath — only its drawables
     * change — so listeners, max/progress and accessibility are untouched.
     */
    fun styleSlider(seekBar: SeekBar) {
        val context = seekBar.context
        if (!isActive(context)) return
        val active = ExpressiveTheme.accent(context)
        val inactive = ContextCompat.getColor(context, R.color.m3_secondary_container)
        // Wrapped in a layer with the progress id, so the bar sets *this* layer's level and only for
        // the primary progress (a bare drawable would also take the secondary progress's level).
        val track = LayerDrawable(arrayOf(SliderTrackDrawable(context, active, inactive))).apply {
            setId(0, android.R.id.progress)
        }
        seekBar.progressDrawable = track
        seekBar.thumb = SliderHandleDrawable(context, active)
        seekBar.thumbOffset = seekBar.thumb.intrinsicWidth / 2
        seekBar.splitTrack = false
    }

    /**
     * The player's play/pause shape morph: a rounded square while paused, a pill while playing — the
     * M3 Expressive way of saying which state a toggle is in by its shape as well as its icon. The
     * press squish ([Material3Motion]) works from whichever of the two it's resting in.
     */
    fun morphPlayButton(button: View, playing: Boolean, animate: Boolean) {
        if (!isActive(button.context)) return
        val motion = Material3Motion.attach(button)?.shape ?: return
        motion.setRest(if (playing) null else dp(button.context, 24f), animate)
    }

    /**
     * Give every M3 button on [activity]'s screen the press motion: corners squish while pressed.
     * Run from onStart for every activity (OnecastApp); views already given one (a button group)
     * keep theirs. Rows inflated later by lists carry no M3-shaped buttons.
     */
    fun decorate(activity: Activity) {
        if (!isActive(activity)) return
        fun walk(view: View) {
            if (Material3Motion.motionOf(view) == null && Material3Motion.shapeOf(view) != null) {
                Material3Motion.attach(view)
            }
            if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))
        }
        walk(activity.window.decorView)
    }

    /**
     * A connected button group: pressing one widens it while its neighbours narrow to make room,
     * then they all spring back (and every member also gets the corner squish).
     */
    fun buttonGroup(vararg buttons: View) {
        if (!isActive(buttons.firstOrNull()?.context ?: return)) return
        val group = Material3Motion.Group(buttons.toList())
        buttons.forEach { Material3Motion.attach(it, group) }
    }

    /**
     * The large top app bar: M3 starts its title at the leading edge, where SESL centres it. The
     * title view is SESL's own (created by its collapsing toolbar), so this re-aligns it in place
     * once the screen's views exist (called from onStart for every activity, see OnecastApp).
     */
    fun styleAppBar(activity: Activity) {
        if (!isActive(activity)) return
        val title = activity.findViewById<TextView>(com.google.android.material.R.id.collapsing_appbar_extended_title) ?: return
        val inset = dp(activity, 24f).toInt()
        title.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        title.setPaddingRelative(inset, title.paddingTop, inset, title.paddingBottom)
        (title.parent as? LinearLayout)?.gravity = Gravity.START or Gravity.CENTER_VERTICAL
    }

    private fun dp(context: Context, value: Float) = value * context.resources.displayMetrics.density

    /** Track half of the M3 slider. The handle is [SliderHandleDrawable], drawn by the bar on top. */
    private class SliderTrackDrawable(
        context: Context,
        @ColorInt active: Int,
        @ColorInt inactive: Int,
    ) : Drawable() {
        private val trackHeight = dp(context, 16f)
        private val outer = dp(context, 8f)
        private val inner = dp(context, 2f)
        // Handle half-width (2dp) + the 6dp gap.
        private val clearance = dp(context, 8f)
        private val stopRadius = dp(context, 2f)
        private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = active }
        private val inactivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = inactive }
        private val path = Path()
        private val rect = RectF()

        override fun onLevelChange(level: Int): Boolean {
            invalidateSelf()
            return true
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            val top = b.exactCenterY() - trackHeight / 2
            val bottom = top + trackHeight
            val x = b.left + b.width() * (level / 10000f)

            val activeEnd = x - clearance
            if (activeEnd > b.left) {
                rect.set(b.left.toFloat(), top, activeEnd, bottom)
                drawSegment(canvas, rect, outer, inner, activePaint)
            }
            val inactiveStart = x + clearance
            if (inactiveStart < b.right) {
                rect.set(inactiveStart, top, b.right.toFloat(), bottom)
                drawSegment(canvas, rect, inner, outer, inactivePaint)
                // Stop indicator: where the track ends, in the active colour.
                val stopX = b.right - outer
                if (stopX - stopRadius > inactiveStart) {
                    canvas.drawCircle(stopX, b.exactCenterY(), stopRadius, activePaint)
                }
            }
        }

        private fun drawSegment(canvas: Canvas, r: RectF, left: Float, right: Float, paint: Paint) {
            val l = left.coerceAtMost(r.width() / 2)
            val rr = right.coerceAtMost(r.width() / 2)
            path.reset()
            path.addRoundRect(r, floatArrayOf(l, l, rr, rr, rr, rr, l, l), Path.Direction.CW)
            canvas.drawPath(path, paint)
        }

        override fun getIntrinsicHeight(): Int = trackHeight.toInt()
        override fun setAlpha(alpha: Int) {
            activePaint.alpha = alpha
            inactivePaint.alpha = alpha
        }
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /** The slider's handle: a 4dp × 44dp primary bar. Ignores tints, so SESL can't recolour it. */
    private class SliderHandleDrawable(context: Context, @ColorInt color: Int) : Drawable() {
        private val width = dp(context, 4f).toInt()
        private val height = dp(context, 44f).toInt()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
        private val rect = RectF()

        override fun draw(canvas: Canvas) {
            rect.set(bounds)
            canvas.drawRoundRect(rect, rect.width() / 2, rect.width() / 2, paint)
        }

        override fun getIntrinsicWidth(): Int = width
        override fun getIntrinsicHeight(): Int = height
        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
            invalidateSelf()
        }
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /**
     * A circular progress ring, drawn around the mini-player's round artwork under the M3 theme.
     * Progress is the drawable's level (0–10000), starting at 12 o'clock.
     */
    class ProgressRingDrawable(context: Context, @ColorInt track: Int, @ColorInt progress: Int) : Drawable() {
        private val stroke = dp(context, 3f)
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = stroke
            color = track
        }
        private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = stroke
            strokeCap = Paint.Cap.ROUND
            color = progress
        }
        private val oval = RectF()

        override fun onLevelChange(level: Int): Boolean {
            invalidateSelf()
            return true
        }

        override fun draw(canvas: Canvas) {
            oval.set(bounds)
            oval.inset(stroke / 2, stroke / 2)
            canvas.drawOval(oval, trackPaint)
            val sweep = 360f * level / 10000f
            if (sweep > 0f) canvas.drawArc(oval, -90f, sweep, false, progressPaint)
        }

        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
