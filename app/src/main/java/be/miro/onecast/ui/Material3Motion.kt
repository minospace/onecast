package be.miro.onecast.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.view.MotionEvent
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import be.miro.onecast.R

/**
 * The Material 3 Expressive press motion, for the M3 theme's buttons (see [Material3]):
 *
 *  - **Shape**: a pressed button's corners squish in (a pill flattens toward a rounded rectangle)
 *    and spring back on release. Works on any background with an `@id/m3_shape` layer.
 *  - **Button groups**: in a connected group (the player's skip | play | skip), the pressed button
 *    widens and its neighbours narrow to make room, then all spring back.
 *
 * Both are driven from one touch listener that never consumes the event, so clicks, long-presses
 * and the player's drag-to-dismiss behave exactly as before.
 */
internal object Material3Motion {

    /** Fast in, as the finger lands. */
    private val PRESS_EASING = PathInterpolator(0.2f, 0f, 0f, 1f)

    /** Back out with a little overshoot: M3 "expressive fast spatial" spring, as a curve. */
    private val RELEASE_EASING = PathInterpolator(0.42f, 1.67f, 0.21f, 0.90f)

    private const val PRESS_MS = 160L
    private const val RELEASE_MS = 420L

    /** The morphable shape layer of [view]'s background, or null if it has none. */
    fun shapeOf(view: View): GradientDrawable? {
        // mutate(): the drawable's state is otherwise shared with every other inflation of it.
        var d: Drawable? = view.background?.mutate() ?: return null
        if (d is InsetDrawable) d = d.drawable
        return (d as? LayerDrawable)?.findDrawableByLayerId(R.id.m3_shape) as? GradientDrawable
    }

    fun motionOf(view: View): Press? = view.getTag(R.id.m3_motion) as? Press

    /** Give [view] the press motion (once), optionally as a member of [group]. */
    @SuppressLint("ClickableViewAccessibility")
    fun attach(view: View, group: Group? = null): Press? {
        motionOf(view)?.let { return it }
        val shape = shapeOf(view)?.let { Shape(view, it) }
        if (shape == null && group == null) return null
        val press = Press(shape, group)
        view.setTag(R.id.m3_motion, press)
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> press.down(v)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> press.up()
            }
            false
        }
        return press
    }

    class Press(val shape: Shape?, private val group: Group?) {
        fun down(view: View) {
            shape?.press()
            group?.press(view)
        }

        fun up() {
            shape?.release()
            group?.release()
        }
    }

    /** The side(s) on which a button of a connected group meets its neighbours. */
    enum class Seam { START, END, BOTH }

    /** Corner motion of one button: resting shape, pressed squish, and state-driven rest changes. */
    class Shape(private val view: View, private val drawable: GradientDrawable) {
        private var radius = Float.NaN
        private var pressed = false
        private var animator: ValueAnimator? = null

        /** Set for a button of a connected group: its corners on that side stay small. */
        var seam: Seam? = null
            set(value) {
                field = value
                // Half the height is only known once laid out, and which side is which only then too.
                view.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
                    if (bottom - top != oldBottom - oldTop && !pressed) set(rest())
                }
                if (view.height > 0) set(rest())
            }

        /** Resting radius in px; null is a pill (half the height). */
        private var restRadius: Float? = null

        private fun dp(value: Float) = value * view.resources.displayMetrics.density

        private fun rest(): Float = restRadius ?: (view.height / 2f).takeIf { it > 0f } ?: dp(999f)

        private fun pressedRadius(): Float {
            val rest = rest()
            return (rest * 0.45f).coerceAtLeast(minOf(rest, dp(8f)))
        }

        /** Change the resting shape (the play button: square when paused, pill when playing). */
        fun setRest(radiusPx: Float?, animate: Boolean) {
            restRadius = radiusPx
            if (!pressed) to(rest(), animate, RELEASE_EASING, RELEASE_MS)
        }

        fun press() {
            pressed = true
            to(pressedRadius(), true, PRESS_EASING, PRESS_MS)
        }

        fun release() {
            if (!pressed) return
            pressed = false
            to(rest(), true, RELEASE_EASING, RELEASE_MS)
        }

        private fun to(target: Float, animate: Boolean, easing: PathInterpolator, ms: Long) {
            animator?.cancel()
            // GradientDrawable caps the radius at half the shorter side, so a pill is "half the
            // height" — start from what's really drawn, or a 999dp radius would stall the animation.
            val from = if (radius.isNaN()) rest() else radius
            if (!animate || view.height == 0 || from == target) {
                set(target)
                return
            }
            animator = ValueAnimator.ofFloat(from, target).apply {
                duration = ms
                interpolator = easing
                addUpdateListener { set(it.animatedValue as Float) }
                start()
            }
        }

        private fun set(value: Float) {
            radius = value.coerceAtLeast(0f)
            val seam = seam
            if (seam == null) {
                drawable.cornerRadius = radius
                return
            }
            // Never more than half the drawn height: past that, all four corners get scaled down
            // together and the small ones would shrink with the round ones.
            val drawn = drawable.bounds.height().takeIf { it > 0 } ?: view.height
            val outer = radius.coerceAtMost(drawn / 2f)
            val inner = dp(8f).coerceAtMost(outer)
            if (seam == Seam.BOTH) {
                drawable.cornerRadius = inner
                return
            }
            val seamOnLeft = (seam == Seam.START) == (view.layoutDirection == View.LAYOUT_DIRECTION_LTR)
            val left = if (seamOnLeft) inner else outer
            val right = if (seamOnLeft) outer else inner
            drawable.cornerRadii = floatArrayOf(left, left, right, right, right, right, left, left)
        }
    }

    /** Width motion shared by the buttons of one connected group. */
    class Group(private val members: List<View>) {
        private var animator: ValueAnimator? = null
        private var rest: IntArray? = null
        private val declared = IntArray(members.size)
        private val weights = FloatArray(members.size)

        fun press(view: View) {
            val index = members.indexOf(view)
            if (index < 0 || members.size < 2) return
            val base = rest ?: IntArray(members.size) { members[it].width }.also { widths ->
                if (widths.any { it == 0 }) return
                members.forEachIndexed { i, m ->
                    declared[i] = m.layoutParams.width
                    // A weighted member (the player's play pill) is pinned to its measured width
                    // for the motion, or it would soak up whatever its neighbours give up.
                    (m.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                        weights[i] = lp.weight
                        lp.weight = 0f
                        lp.width = widths[i]
                        m.layoutParams = lp
                    }
                }
                rest = widths
            }
            val density = view.resources.displayMetrics.density
            val wanted = (base[index] * 0.18f).coerceIn(10 * density, 24 * density) / (members.size - 1)
            // Each neighbour gives up its share, but never so much that its label stops fitting.
            val shrinks = FloatArray(members.size) { i ->
                if (i == index) 0f else wanted.coerceAtMost((base[i] - minWidth(members[i], base[i])).coerceAtLeast(0f))
            }
            val grow = shrinks.sum()
            if (grow < 1f) return
            val targets = IntArray(members.size) { i ->
                if (i == index) (base[i] + grow).toInt() else (base[i] - shrinks[i]).toInt()
            }
            animateTo(targets, PRESS_EASING, PRESS_MS, done = null)
        }

        /** The narrowest [view] can go: its label plus padding and icon, or 80% for an icon button. */
        private fun minWidth(view: View, base: Int): Float {
            if (view !is TextView || view.text.isNullOrEmpty()) return base * 0.8f
            val icons = view.compoundDrawablesRelative.sumOf { it?.intrinsicWidth ?: 0 } +
                if (view.compoundDrawablesRelative.any { it != null }) view.compoundDrawablePadding else 0
            // +2px: measureText rounds down; a hair short and the label wraps out of sight.
            return view.paint.measureText(view.text.toString()) + view.paddingStart + view.paddingEnd + icons + 2
        }

        fun release() {
            val base = rest ?: return
            animateTo(base, RELEASE_EASING, RELEASE_MS) {
                // Back to the layout's own widths, so a label that changes later (the speed button)
                // can still size itself.
                members.forEachIndexed { i, m ->
                    m.layoutParams = m.layoutParams.apply {
                        width = declared[i]
                        (this as? LinearLayout.LayoutParams)?.weight = weights[i]
                    }
                }
                rest = null
            }
        }

        private fun animateTo(targets: IntArray, easing: PathInterpolator, ms: Long, done: (() -> Unit)?) {
            animator?.cancel()
            val from = IntArray(members.size) { members[it].width }
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = ms
                interpolator = easing
                addUpdateListener {
                    val f = it.animatedValue as Float
                    members.forEachIndexed { i, m ->
                        val w = (from[i] + (targets[i] - from[i]) * f).toInt().coerceAtLeast(1)
                        if (m.layoutParams.width != w) m.layoutParams = m.layoutParams.apply { width = w }
                    }
                }
                if (done != null) {
                    addListener(object : AnimatorListenerAdapter() {
                        private var cancelled = false
                        override fun onAnimationCancel(animation: Animator) {
                            cancelled = true
                        }

                        override fun onAnimationEnd(animation: Animator) {
                            if (!cancelled) done()
                        }
                    })
                }
                start()
            }
        }
    }
}
