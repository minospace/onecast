package be.miro.onecast.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.core.content.ContextCompat
import be.miro.onecast.R

/**
 * Dress [root] as one choice in a picker that shows its options as pictures ([CoverShapeDialog],
 * [ColorThemeDialog]), named by [label]. The current choice has an outline and a check in [accent],
 * and says so to a screen reader.
 */
internal fun stylePickerItem(root: View, label: TextView, selected: Boolean, accent: Int = ExpressiveTheme.accent(root.context)) {
    val context = root.context
    val density = context.resources.displayMetrics.density
    fun dp(value: Float) = (value * density).toInt()
    val radius = DesignTokens.radiusMd(context)
    val outline = GradientDrawable().apply {
        cornerRadius = radius
        setColor(Color.TRANSPARENT)
        if (selected) setStroke(dp(2f), accent)
    }
    val mask = GradientDrawable().apply {
        cornerRadius = radius
        setColor(Color.WHITE)
    }
    val ripple = DesignTokens.color(context, android.R.attr.colorControlHighlight)
    root.background = RippleDrawable(ColorStateList.valueOf(ripple), outline, mask)
    if (selected) {
        val check = ContextCompat.getDrawable(context, R.drawable.ic_check)?.mutate()?.apply {
            setTint(accent)
            setBounds(0, 0, dp(16f), dp(16f))
        }
        label.setCompoundDrawablesRelative(check, null, null, null)
    }
    root.accessibilityDelegate = object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.className = "android.widget.RadioButton"
            info.isCheckable = true
            info.isChecked = selected
        }
    }
}
