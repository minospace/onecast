package be.miro.onecast.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.View
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import be.miro.onecast.R

/**
 * The design system's rounded list group for a [RecyclerView]: consecutive rows that share a group
 * sit together on one `surface` card with `radius-lg` (26dp) corners, separated by inset hairlines,
 * with `space-3` (12dp) between groups. Rows keep their own 12dp side margins (`Onecast.Row`).
 *
 * Under the Material 3 theme the same groups are *segmented*, the M3 Expressive list style: every
 * row is its own card, with small inner corners (`appListInnerRadius`), a 2dp gap between rows
 * (`appListRowGap`) and no hairlines (`appListDividers`). All three come from the theme.
 *
 * The decoration owns each grouped row's background rather than the adapter, because a row's place
 * in its group (first, middle, last, alone) changes whenever a neighbour is inserted or removed —
 * often without the row itself being rebound. Working it out at draw time keeps the corners right
 * through every diff and animation.
 *
 * [groupOf] maps an adapter position to a group key: rows with equal keys next to each other form
 * one group, and `null` leaves a row (a header, say) out of any group. [dividerStartInset] is where
 * the hairline starts, measured from the group's left edge — past the artwork on rows that have
 * some, so the line runs under the text only.
 */
class GroupedListDecoration(
    context: Context,
    private val dividerStartInset: Int,
    private val groupOf: (position: Int) -> Any?,
) : RecyclerView.ItemDecoration() {

    private val radius = DesignTokens.radiusLg(context)
    private val innerRadius = DesignTokens.listInnerRadius(context)
    private val rowGap = DesignTokens.listRowGap(context).toInt()
    private val dividers = DesignTokens.listDividers(context)
    private val dividerEndInset = context.resources.getDimensionPixelSize(R.dimen.row_padding_horizontal)
    private val groupGap = context.resources.getDimensionPixelSize(R.dimen.gutter)
    private val surface = AmoledTheme.surface(context)
    private val ripple = ColorStateList.valueOf(context.themeColor(android.R.attr.colorControlHighlight))
    private val dividerPaint = Paint().apply {
        color = DesignTokens.divider(context)
        strokeWidth = context.resources.displayMetrics.density
    }

    override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
        val position = parent.getChildAdapterPosition(view)
        if (position <= 0) return
        val group = groupOf(position) ?: return
        // A gap above the first row of every group but the very first item, and the (M3-only) row
        // gap inside a group.
        outRect.top = if (groupOf(position - 1) != group) groupGap else rowGap
    }

    override fun onDraw(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        val count = parent.adapter?.itemCount ?: return
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i)
            val position = parent.getChildAdapterPosition(child)
            // Mid-removal: keep whatever the row last had.
            if (position == RecyclerView.NO_POSITION) continue
            val shape = shapeAt(position, count) ?: continue
            if (child.getTag(R.id.tag_group_shape) != shape) {
                child.background = background(shape)
                child.setTag(R.id.tag_group_shape, shape)
            }
        }
    }

    override fun onDrawOver(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        if (!dividers) return
        val count = parent.adapter?.itemCount ?: return
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i)
            val position = parent.getChildAdapterPosition(child)
            if (position == RecyclerView.NO_POSITION) continue
            val shape = shapeAt(position, count) ?: continue
            if (shape == Shape.LAST || shape == Shape.SINGLE) continue
            val y = child.bottom + child.translationY - dividerPaint.strokeWidth / 2
            dividerPaint.alpha = (child.alpha * 255).toInt()
            c.drawLine(
                child.left + child.translationX + dividerStartInset,
                y,
                child.right + child.translationX - dividerEndInset,
                y,
                dividerPaint,
            )
        }
    }

    private fun shapeAt(position: Int, count: Int): Shape? {
        val group = groupOf(position) ?: return null
        val joinsAbove = position > 0 && groupOf(position - 1) == group
        val joinsBelow = position < count - 1 && groupOf(position + 1) == group
        return when {
            joinsAbove && joinsBelow -> Shape.MIDDLE
            joinsAbove -> Shape.LAST
            joinsBelow -> Shape.FIRST
            else -> Shape.SINGLE
        }
    }

    private fun background(shape: Shape): RippleDrawable {
        val top = if (shape == Shape.FIRST || shape == Shape.SINGLE) radius else innerRadius
        val bottom = if (shape == Shape.LAST || shape == Shape.SINGLE) radius else innerRadius
        return rowBackground(surface, ripple, top, bottom)
    }

    private enum class Shape { FIRST, MIDDLE, LAST, SINGLE }

    companion object {
        /**
         * Make [view] a one-row group on its own — for a grouped row that isn't in a list (the
         * "Create a custom podcast" row on the Add podcast screen).
         */
        fun applySingleRow(view: View) {
            val context = view.context
            val radius = DesignTokens.radiusLg(context)
            view.background = rowBackground(
                AmoledTheme.surface(context),
                ColorStateList.valueOf(context.themeColor(android.R.attr.colorControlHighlight)),
                radius,
                radius,
            )
        }

        /**
         * Make [rows] one list group outside a list (the options on the Software update screen):
         * rounded outer corners, the theme's inner corners and row gap, and [dividers] (hairline
         * views placed between the rows) shown only where the theme uses them.
         */
        fun applyGroup(rows: List<View>, dividers: List<View> = emptyList()) {
            val context = rows.firstOrNull()?.context ?: return
            val radius = DesignTokens.radiusLg(context)
            val inner = DesignTokens.listInnerRadius(context)
            val gap = DesignTokens.listRowGap(context).toInt()
            val showDividers = DesignTokens.listDividers(context)
            val ripple = ColorStateList.valueOf(context.themeColor(android.R.attr.colorControlHighlight))
            rows.forEachIndexed { i, row ->
                row.background = rowBackground(
                    AmoledTheme.surface(context),
                    ripple,
                    if (i == 0) radius else inner,
                    if (i == rows.lastIndex) radius else inner,
                )
                if (i > 0) (row.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.let {
                    it.topMargin = if (showDividers) 0 else gap
                    row.layoutParams = it
                }
            }
            // The hairline runs between the rows' side paddings, on the group's surface.
            val inset = context.resources.getDimensionPixelSize(R.dimen.row_padding_horizontal)
            dividers.forEach {
                it.visibility = if (showDividers) View.VISIBLE else View.GONE
                it.background = android.graphics.drawable.LayerDrawable(
                    arrayOf(
                        android.graphics.drawable.ColorDrawable(AmoledTheme.surface(context)),
                        android.graphics.drawable.InsetDrawable(
                            android.graphics.drawable.ColorDrawable(DesignTokens.divider(context)),
                            inset, 0, inset, 0,
                        ),
                    ),
                )
            }
        }

        /** A row's surface, rounded on the given corners, with a ripple clipped to the same shape. */
        private fun rowBackground(surface: Int, ripple: ColorStateList, top: Float, bottom: Float): RippleDrawable {
            val fill = GradientDrawable().apply {
                setColor(surface)
                cornerRadii = floatArrayOf(top, top, top, top, bottom, bottom, bottom, bottom)
            }
            // No separate mask: the ripple is clipped to the rounded fill.
            return RippleDrawable(ripple, fill, null)
        }

        private fun Context.themeColor(attr: Int): Int {
            val typed = TypedValue()
            theme.resolveAttribute(attr, typed, true)
            return if (typed.resourceId != 0) ContextCompat.getColor(this, typed.resourceId) else typed.data
        }
    }
}
