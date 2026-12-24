package be.miro.onecast.ui

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.util.TypedValue
import androidx.appcompat.app.AlertDialog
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
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.SeekBar
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.content.res.ColorStateList
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import androidx.appcompat.widget.Toolbar
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.appbar.CollapsingToolbarLayout
import dev.oneuiproject.oneui.layout.ToolbarLayout
import com.google.android.material.snackbar.Snackbar
import androidx.annotation.ColorInt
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
        val inactive = DesignTokens.color(context, R.attr.m3SecondaryContainer)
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
     * The player's play/pause shape morph: a pill while paused, a rounded square while playing — the
     * M3 Expressive toggle, whose "selected" state is the square one, saying the state by its shape
     * as well as its icon and label. The press squish ([Material3Motion]) works from either.
     */
    fun morphPlayButton(button: View, playing: Boolean, animate: Boolean) {
        if (!isActive(button.context)) return
        val motion = Material3Motion.attach(button)?.shape ?: return
        motion.setRest(if (playing) dp(button.context, 28f) else null, animate)
    }

    /**
     * Give every M3 button on [activity]'s screen the press motion: corners squish while pressed.
     * Run from onStart for every activity (OnecastApp); views already given one (a button group)
     * keep theirs. Rows inflated later by lists carry no M3-shaped buttons.
     */
    fun decorate(activity: Activity) {
        if (!isActive(activity)) return
        decorateTree(activity.window.decorView)
    }

    /**
     * [decorate] for views inflated after onStart (a sheet's content): the press motion on M3
     * buttons, the M3 loading indicator in place of spinners.
     */
    fun decorateTree(root: View) {
        if (!isActive(root.context)) return
        fun walk(view: View) {
            if (Material3Motion.motionOf(view) == null && Material3Motion.shapeOf(view) != null) {
                Material3Motion.attach(view)
            }
            if (view is ProgressBar && view !is SeekBar && view.isIndeterminate) styleLoading(view)
            if (view is SwipeRefreshLayout) styleRefresh(view)
            if (view is ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))
        }
        walk(root)
    }

    /**
     * The More options dots end 16dp from the screen's edge, as far in as the title starts on the
     * other side. Only what's drawn moves (and the press ripple with it): SESL sets the button's own
     * padding again on every layout, so changing that would lay the screen out forever, and moving
     * the button would take its menu and touch target along.
     */
    private fun alignOverflow(toolbar: Toolbar) {
        val button = toolbar.findViewById<ViewGroup>(androidx.appcompat.R.id.sesl_action_bar_overflow_button) ?: return
        val dots = button.getChildAt(0) as? ImageView ?: return
        if (dots.width == 0) return
        val drawn = dots.paddingLeft + (dots.width - dots.paddingLeft - dots.paddingRight) / 2f
        // The dots are 4dp wide, so their centre belongs 18dp from the edge.
        val edge = dp(toolbar.context, 18f)
        val wanted = if (toolbar.layoutDirection == View.LAYOUT_DIRECTION_RTL) edge else dots.width - edge
        dots.scrollX = (drawn - wanted).toInt()
        val half = dots.height / 2
        val x = wanted.toInt()
        dots.background?.setHotspotBounds(x - half, 0, x + half, dots.height)
    }

    /** The M3 loading indicator (a morphing shape) in place of the spinner of indeterminate [bar]. */
    fun styleLoading(bar: ProgressBar) {
        val context = bar.context
        if (!isActive(context) || bar.indeterminateDrawable is LoadingIndicatorDrawable) return
        bar.indeterminateDrawable = LoadingIndicatorDrawable(context, ExpressiveTheme.accent(context))
    }

    /**
     * Pull-to-refresh with the M3 loading indicator: the contained one (on-primary-container on a
     * primary-container disc) instead of SESL's dots. SESL's layout keeps doing the work — the pull,
     * the trigger, the disc's travel and scale — and only the picture on the disc changes. Its own
     * progress drawable still gets every update, so it's kept as the source of the indicator's
     * pose: its invalidations redraw the disc (so the shape turns with the pull) and its alpha fades
     * the shape in with the disc.
     */
    fun styleRefresh(layout: SwipeRefreshLayout) {
        val context = layout.context
        if (!isActive(context)) return
        val circle = (0 until layout.childCount).map { layout.getChildAt(it) }
            .firstOrNull { it is ImageView } as? ImageView ?: return
        if (circle.drawable is LoadingIndicatorDrawable) return
        layout.setProgressBackgroundColorSchemeColor(DesignTokens.color(context, R.attr.m3PrimaryContainer))
        val indicator = LoadingIndicatorDrawable(context, DesignTokens.color(context, R.attr.m3OnPrimaryContainer))
        val sesl = runCatching {
            SwipeRefreshLayout::class.java.getDeclaredField("mProgress").apply { isAccessible = true }.get(layout) as? Drawable
        }.getOrNull()
        indicator.onDisc = true
        circle.setImageDrawable(indicator)
        indicator.follow = { layout.isRefreshing }
        indicator.pull = {
            val travel = (layout.progressViewEndOffset - layout.progressViewStartOffset).coerceAtLeast(1)
            (circle.top - layout.progressViewStartOffset) / travel.toFloat()
        }
        if (sesl != null) {
            indicator.alphaSource = { if (layout.isRefreshing) 255 else sesl.alpha }
            // Drawables hold their callback weakly: keep it alive with the view.
            val forward = object : Drawable.Callback {
                override fun invalidateDrawable(who: Drawable) = circle.invalidate()
                override fun scheduleDrawable(who: Drawable, what: Runnable, `when`: Long) = Unit
                override fun unscheduleDrawable(who: Drawable, what: Runnable) = Unit
            }
            circle.setTag(R.id.m3_refresh_callback, forward)
            sesl.callback = forward
        }
    }

    /**
     * The M3 snackbar: `inverse-surface` with 4dp corners at elevation 3, body-medium text in
     * `inverse-on-surface` and the action in `inverse-primary`, spanning the screen less its
     * margins. Restyles SESL's own (its rounded, translucent One UI pill) in place.
     */
    fun styleSnackbar(bar: Snackbar) {
        val context = bar.context
        if (!isActive(context)) return
        val content = bar.view.findViewById<ViewGroup>(com.google.android.material.R.id.snackbar_layout) ?: return
        fun px(v: Float) = dp(context, v).toInt()
        bar.view.background = ColorDrawable(0)
        content.background = GradientDrawable().apply {
            cornerRadius = dp(context, 4f)
            setColor(DesignTokens.color(context, R.attr.m3InverseSurface))
        }
        content.elevation = dp(context, 6f)
        content.minimumHeight = px(48f)
        (content.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT
            lp.marginStart = px(12f)
            lp.marginEnd = px(12f)
            content.layoutParams = lp
        }
        content.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.apply {
            setTextColor(DesignTokens.color(context, R.attr.m3InverseOnSurface))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setPaddingRelative(px(16f), px(14f), px(8f), px(14f))
        }
        content.findViewById<TextView>(com.google.android.material.R.id.snackbar_action)?.apply {
            setTextColor(DesignTokens.color(context, R.attr.m3InversePrimary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            isAllCaps = false
            minHeight = px(40f)
            setPaddingRelative(px(12f), 0, px(12f), 0)
            background = RippleDrawable(
                ColorStateList.valueOf(DesignTokens.color(context, R.attr.m3InversePrimary) and 0x29FFFFFF),
                null,
                GradientDrawable().apply { cornerRadius = dp(context, 20f); setColor(0xFFFFFFFF.toInt()) },
            )
            (layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                lp.marginEnd = px(8f)
                lp.height = px(40f)
                layoutParams = lp
            }
        }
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
     * Buttons styled as a connected group (`?attr/onecast…PairStartStyle` / `…PairMiddleStyle` /
     * `…PairEndStyle`): a [buttonGroup] whose corners stay small where two of them meet.
     */
    fun connectedGroup(vararg buttons: View) {
        buttonGroup(*buttons)
        buttons.forEachIndexed { i, button ->
            Material3Motion.motionOf(button)?.shape?.seam = when (i) {
                0 -> Material3Motion.Seam.END
                buttons.lastIndex -> Material3Motion.Seam.START
                else -> Material3Motion.Seam.BOTH
            }
        }
    }

    /**
     * The M3 large top app bar, made from SESL's expanded one: 152dp tall instead of SESL's ~40% of
     * the screen, the toolbar row (navigation, actions) along the top instead of the bottom, and the
     * headline-medium title under it, at the leading edge and the bottom of the bar, where SESL
     * centres a much larger title above the toolbar. SESL still does the collapsing — the title
     * scrolls up under the pinned toolbar row and fades, and the row's own small title fades in.
     * Its views are its own (created by its collapsing toolbar), so this re-arranges them in place
     * once the screen's views exist (called from onStart for every activity, see OnecastApp).
     */
    fun styleAppBar(activity: Activity) {
        if (!isActive(activity)) return
        val title = activity.findViewById<TextView>(com.google.android.material.R.id.collapsing_appbar_extended_title) ?: return
        fun px(v: Float) = dp(activity, v).toInt()
        title.gravity = Gravity.START or Gravity.BOTTOM
        title.setPaddingRelative(px(16f), 0, px(16f), 0)
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
        title.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        val titleLayout = title.parent as? LinearLayout ?: return
        titleLayout.gravity = Gravity.START or Gravity.BOTTOM
        (titleLayout.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            if (lp.gravity != Gravity.BOTTOM) {
                lp.gravity = Gravity.BOTTOM
                titleLayout.layoutParams = lp
            }
        }
        (titleLayout.parent as? LinearLayout)?.let { parent ->
            parent.gravity = Gravity.START or Gravity.BOTTOM
            parent.setPadding(0, 0, 0, px(12f))
        }
        val collapsing = generateSequence(titleLayout.parent) { it.parent }
            .firstOrNull { it is CollapsingToolbarLayout } as? CollapsingToolbarLayout ?: return
        val appBar = collapsing.parent as? AppBarLayout ?: return
        val layout = generateSequence(appBar.parent) { it.parent }.firstOrNull { it is ToolbarLayout } as? ToolbarLayout ?: return
        val toolbar = layout.toolbar
        // Without a back button (Home) there's nothing to put above the title but the menu, so the
        // two share a line: the row sits at the bottom, over the title and see-through.
        val sharedLine = toolbar.navigationIcon == null
        if (sharedLine) toolbar.background = null
        // The main toolbar and the one that stands in for it in action mode.
        for (i in 0 until collapsing.childCount) {
            val child = collapsing.getChildAt(i)
            if (child !is Toolbar) continue
            val lp = child.layoutParams as? FrameLayout.LayoutParams ?: continue
            val gravity = if (sharedLine) Gravity.BOTTOM else Gravity.TOP
            if (lp.gravity != gravity) {
                lp.gravity = gravity
                child.layoutParams = lp
            }
        }
        if (appBar.getTag(R.id.m3_app_bar) != null) return
        appBar.setTag(R.id.m3_app_bar, true)
        // M3's 64dp toolbar row plus the 88dp title area, or on a shared line just the row and a
        // little room above it. ToolbarLayout sets SESL's own height again whenever it refreshes
        // (on attach, on configuration changes), so this is re-asserted after every layout of the
        // bar, while the bar is the expanding kind.
        val keepHeight = Runnable {
            alignOverflow(toolbar)
            if (!layout.isExpandable) return@Runnable
            var target = px(64f + 88f)
            if (sharedLine) {
                val row = toolbar.height.takeIf { it > 0 } ?: return@Runnable
                target = row + px(24f)
                // The title as tall as the row's own content, so both are centred on the same line.
                // SESL leaves 24dp under the title, inside its layout.
                titleLayout.setPadding(0, 0, 0, 0)
                (title.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                    if (lp.bottomMargin != 0) {
                        lp.bottomMargin = 0
                        title.layoutParams = lp
                    }
                }
                (titleLayout.parent as? View)?.setPadding(0, 0, 0, toolbar.paddingBottom)
                val line = row - toolbar.paddingTop - toolbar.paddingBottom
                // Only on a change: setting it asks for a layout, which brings us back here.
                if (title.minHeight != line) title.minHeight = line
                val gravity = Gravity.START or Gravity.CENTER_VERTICAL
                if (title.gravity != gravity) title.gravity = gravity
            }
            if (appBar.layoutParams?.height != target) appBar.seslSetCustomHeight(target)
        }
        keepHeight.run()
        appBar.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> v.post(keepHeight) }
    }

    /**
     * Finish a Material 3 dialog. The theme already gives every AlertDialog the M3 layout, container
     * and motion (ThemeOverlay.Onecast.Material3.Dialog); this undoes what SESL's AlertController
     * then forces in code: it pins the window to the bottom of the screen, sets One UI text sizes
     * and paddings, and shows a divider between the buttons. Needs the dialog's views, so call it
     * once the dialog is created ([DialogBuilder] does, and OnecastApp does for dialog fragments).
     */
    fun styleDialog(dialog: Dialog) {
        if (dialog !is AlertDialog || !isActive(dialog.context)) return
        val root = dialog.findViewById<View>(androidx.appcompat.R.id.parentPanel) ?: return
        if (root.tag != "m3_dialog" || root.getTag(R.id.m3_dialog_styled) != null) return
        root.setTag(R.id.m3_dialog_styled, true)
        val context = dialog.context
        fun px(v: Float) = dp(context, v).toInt()

        dialog.window?.let { window ->
            window.setGravity(Gravity.CENTER)
            // 280-560dp wide, at least 24dp in from the screen edges.
            val screen = context.resources.displayMetrics.widthPixels
            val width = (screen - px(48f)).coerceIn(px(280f), px(560f)).coerceAtMost(screen)
            window.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        // SESL re-runs its own padding setup after the dialog's first layout (and on rotation), from
        // a posted runnable; re-apply ours after it each time. Setting equal values is a no-op.
        val paddings = Runnable { applyDialogSpacing(dialog) }
        paddings.run()
        root.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> v.post(paddings) }
        dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            maxLines = Int.MAX_VALUE
            ellipsize = null
        }
        dialog.findViewById<TextView>(android.R.id.message)?.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        for (id in intArrayOf(androidx.appcompat.R.id.sem_divider1, androidx.appcompat.R.id.sem_divider2)) {
            dialog.findViewById<View>(id)?.visibility = View.GONE
        }
        for (which in intArrayOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL)) {
            dialog.getButton(which)?.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }
    }

    /** The M3 dialog's spacing: 24dp padding, 16dp under the title, 24dp around the buttons. */
    private fun applyDialogSpacing(dialog: AlertDialog) {
        val context = dialog.context
        fun px(v: Float) = dp(context, v).toInt()
        dialog.findViewById<View>(androidx.appcompat.R.id.parentPanel)?.setPadding(0, px(24f), 0, 0)
        dialog.findViewById<View>(androidx.appcompat.R.id.title_template)
            ?.setPaddingRelative(px(24f), 0, px(24f), px(16f))
        dialog.findViewById<View>(androidx.appcompat.R.id.scrollView)?.setPaddingRelative(px(24f), 0, px(24f), 0)
        dialog.findViewById<View>(android.R.id.message)?.let { message ->
            val lp = message.layoutParams as? ViewGroup.MarginLayoutParams ?: return@let
            if (lp.marginStart != 0 || lp.marginEnd != 0 || lp.topMargin != 0 || lp.bottomMargin != 0) {
                lp.setMargins(0, 0, 0, 0)
                lp.marginStart = 0
                lp.marginEnd = 0
                message.layoutParams = lp
            }
        }
        // 24dp from the content to the visible (40dp) buttons and from them to the bottom edge;
        // the 48dp touch targets take 4dp of each.
        dialog.findViewById<View>(androidx.appcompat.R.id.buttonBarLayout)
            ?.setPaddingRelative(px(12f), px(20f), px(12f), px(20f))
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
}
