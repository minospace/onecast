package be.miro.onecast.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.view.menu.ListMenuItemView
import androidx.appcompat.view.menu.MenuItemImpl
import androidx.core.content.ContextCompat
import be.miro.onecast.R

/**
 * An item in a popup menu (the toolbar's More options and every PopupMenu): `res/layout/
 * sesl_popup_menu_item_layout.xml` replaces SESL's layout of that name to put this class in it.
 *
 * Under the Material 3 theme it's an M3 Expressive menu item: a label in a 44dp pill, a checked item
 * filled with `tertiary-fixed-dim` and led by a check, and a plain line between groups. Otherwise it
 * does nothing and the item is SESL's own.
 */
@SuppressLint("RestrictedApi")
class OverflowMenuItemView(context: Context, attrs: AttributeSet?) : ListMenuItemView(context, attrs) {

    private val material3 = Material3.isActive(context)
    private var item: MenuItemImpl? = null

    private fun px(dp: Float) = (dp * resources.displayMetrics.density).toInt()

    override fun onFinishInflate() {
        super.onFinishInflate()
        if (!material3) return
        minimumHeight = 0
        minimumWidth = px(112f)
        findViewById<LinearLayout>(androidx.appcompat.R.id.content)?.apply {
            setPadding(0, 0, 0, 0)
            minimumHeight = px(44f)
            gravity = Gravity.CENTER_VERTICAL
            (layoutParams as MarginLayoutParams).setMargins(px(4f), px(2f), px(4f), px(2f))
            // The label's block: the pill's own padding does the insetting (see render).
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child is ViewGroup) (child.layoutParams as MarginLayoutParams).marginStart = 0
            }
        }
    }

    override fun initialize(itemData: MenuItemImpl, menuType: Int) {
        item = itemData
        super.initialize(itemData, menuType)
        if (material3) render(itemData)
    }

    private fun render(item: MenuItemImpl) {
        val checked = item.isCheckable && item.isChecked
        val title = findViewById<TextView>(androidx.appcompat.R.id.title) ?: return
        title.setTextColor(
            DesignTokens.color(context, if (checked) R.attr.m3OnTertiaryFixed else R.attr.m3OnSurface),
        )
        title.alpha = if (item.isEnabled) 1f else 0.38f
        val check = if (checked) {
            ContextCompat.getDrawable(context, R.drawable.m3_menu_check_on)?.mutate()?.apply { setBounds(0, 0, px(20f), px(20f)) }
        } else {
            null
        }
        title.setCompoundDrawablesRelative(check, null, null, null)
        title.compoundDrawablePadding = px(8f)
        title.setPaddingRelative(px(if (checked) 12f else 20f), 0, px(20f), 0)
        // Say how wide the whole item is: the menu's own measuring misses the check, and the label of
        // a checked item would wrap.
        val label = kotlin.math.ceil(title.paint.measureText(item.title?.toString().orEmpty())).toInt()
        minimumWidth = maxOf(px(112f), label + px(if (checked) 60f else 40f) + px(8f) + 1)

        fun pill(color: Int) = GradientDrawable().apply {
            cornerRadius = 24f * resources.displayMetrics.density
            setColor(color)
        }
        findViewById<View>(androidx.appcompat.R.id.content)?.background = RippleDrawable(
            ColorStateList.valueOf(DesignTokens.color(context, R.attr.m3StateLayer)),
            pill(if (checked) DesignTokens.color(context, R.attr.m3TertiaryFixedDim) else Color.TRANSPARENT),
            pill(Color.WHITE),
        )
    }

    // The pill and its check say it; SESL's check box would sit at the other end of the row.
    override fun setCheckable(checkable: Boolean) {
        if (!material3) super.setCheckable(checkable)
    }

    override fun setChecked(checked: Boolean) {
        if (!material3) super.setChecked(checked) else item?.let(::render)
    }

    override fun setGroupDividerEnabled(groupDividerEnabled: Boolean) {
        if (!material3) return super.setGroupDividerEnabled(groupDividerEnabled)
        findViewById<View>(R.id.m3_menu_divider)?.visibility = if (groupDividerEnabled) View.VISIBLE else View.GONE
        // SESL's (dotted) one shows by default.
        findViewById<View>(androidx.appcompat.R.id.group_divider)?.visibility = View.GONE
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        val item = item ?: return
        if (material3 && item.isCheckable) {
            info.isCheckable = true
            info.isChecked = item.isChecked
        }
    }
}
