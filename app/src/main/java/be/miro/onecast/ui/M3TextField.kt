package be.miro.onecast.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.Editable
import android.text.TextWatcher
import android.util.LayoutDirection
import android.util.TypedValue
import android.widget.EditText
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat
import be.miro.onecast.R

/**
 * The Material 3 filled text field, for the fields the Material 3 theme styles (those whose style
 * is `Onecast.Material3.TextField`, tagged "m3_text_field"): a `surface-container-highest` box with
 * 4dp top corners and an active indicator along the bottom (1dp, 2dp primary while focused), and a
 * label that sits in the field like a placeholder until it's focused or filled, then floats up
 * above the text in label size. The design system asks for filled fields on a plain page and never
 * a placeholder in place of a label.
 *
 * It's all one background drawable, so the EditText stays as it is: the label is the field's own
 * hint (drawn by the background, while the hint itself is made invisible, so screen readers still
 * announce it).
 */
object M3TextField {

    const val TAG = "m3_text_field"

    fun attach(field: EditText) {
        if (field.tag != TAG || field.getTag(R.id.m3_text_field) != null) return
        val context = field.context
        val label = field.hint?.toString().orEmpty()
        val background = FilledFieldDrawable(context, label)
        field.setTag(R.id.m3_text_field, background)
        field.background = background
        field.setHintTextColor(0)
        val px = { v: Float -> (v * context.resources.displayMetrics.density).toInt() }
        // Label 8dp from the top (16dp line), the text below it, 8dp under it: 56dp for one line.
        field.setPaddingRelative(px(16f), px(24f), px(16f), px(8f))
        background.setFloating(field.isFocused || !field.text.isNullOrEmpty(), animate = false)
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                background.setFloating(field.isFocused || !s.isNullOrEmpty(), animate = true)
            }
        })
        val previous = field.onFocusChangeListener
        field.setOnFocusChangeListener { v, hasFocus ->
            background.setFloating(hasFocus || !field.text.isNullOrEmpty(), animate = true)
            previous?.onFocusChange(v, hasFocus)
        }
    }

    private class FilledFieldDrawable(context: Context, private val label: String) : Drawable() {
        private val density = context.resources.displayMetrics.density
        private val scaled = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 1f, context.resources.displayMetrics)
        @ColorInt private val container = ContextCompat.getColor(context, R.color.m3_surface_container_highest)
        @ColorInt private val indicator = ContextCompat.getColor(context, R.color.m3_on_surface_variant)
        @ColorInt private val primary = ExpressiveTheme.accent(context)
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = container }
        private val line = Paint(Paint.ANTI_ALIAS_FLAG)
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create("sans-serif", Typeface.NORMAL) }
        private val path = Path()
        private val rect = RectF()
        private var focused = false
        private var float = 0f
        private var animator: ValueAnimator? = null

        fun setFloating(floating: Boolean, animate: Boolean) {
            val target = if (floating) 1f else 0f
            animator?.cancel()
            if (!animate || target == float) {
                float = target
                invalidateSelf()
                return
            }
            animator = ValueAnimator.ofFloat(float, target).apply {
                duration = 150
                addUpdateListener {
                    float = it.animatedValue as Float
                    invalidateSelf()
                }
                start()
            }
        }

        override fun isStateful(): Boolean = true

        override fun onStateChange(state: IntArray): Boolean {
            val now = state.contains(android.R.attr.state_focused)
            if (now == focused) return false
            focused = now
            invalidateSelf()
            return true
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            val corner = 4 * density
            rect.set(b)
            path.reset()
            path.addRoundRect(rect, floatArrayOf(corner, corner, corner, corner, 0f, 0f, 0f, 0f), Path.Direction.CW)
            canvas.drawPath(path, fill)

            val thickness = (if (focused) 2 else 1) * density
            line.color = if (focused) primary else indicator
            canvas.drawRect(b.left.toFloat(), b.bottom - thickness, b.right.toFloat(), b.bottom.toFloat(), line)

            if (label.isEmpty()) return
            // At rest: body-large, centred on the first line; floating: body-small, 8dp from the top.
            text.textSize = (16 - 4 * float) * scaled
            text.color = if (focused) primary else indicator
            val centre = b.top + (28 - 12 * float) * density
            val fm = text.fontMetrics
            val baseline = centre - (fm.ascent + fm.descent) / 2
            val inset = 16 * density
            val rtl = layoutDirection == LayoutDirection.RTL
            val x = if (rtl) b.right - inset - text.measureText(label) else b.left + inset
            canvas.drawText(label, x, baseline, text)
        }

        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
