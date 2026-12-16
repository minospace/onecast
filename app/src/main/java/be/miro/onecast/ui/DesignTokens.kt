package be.miro.onecast.ui

import android.content.Context
import android.util.TypedValue
import androidx.annotation.AttrRes
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat
import be.miro.onecast.R

/**
 * The design-system tokens for code that paints by hand, resolved from the theme (`?attr/app*`,
 * see attrs.xml) rather than from `R.color.app_*` / `R.dimen.radius_*`, so they follow the optional
 * Material 3 theme ([ExpressiveTheme]). Pass a context carrying the activity's theme.
 */
object DesignTokens {

    @ColorInt fun page(context: Context): Int = color(context, R.attr.appPage)
    @ColorInt fun surfaceRaised(context: Context): Int = color(context, R.attr.appSurfaceRaised)
    @ColorInt fun divider(context: Context): Int = color(context, R.attr.appDivider)
    @ColorInt fun danger(context: Context): Int = color(context, R.attr.appDanger)

    /** Group and card surface, before pure-black mode — use [AmoledTheme.surface] to paint one. */
    @ColorInt fun surface(context: Context): Int = color(context, R.attr.appSurface)

    /** radius-sm: thumbnails and artwork. */
    fun radiusSm(context: Context): Float = dimension(context, R.attr.appRadiusSm)

    /** radius-md: the mini-player. */
    fun radiusMd(context: Context): Float = dimension(context, R.attr.appRadiusMd)

    /** Grid artwork: radius-sm in One UI, corner-large under the M3 theme. */
    fun radiusArtwork(context: Context): Float = dimension(context, R.attr.appRadiusArtwork)

    /** The full player's artwork: radius-sm in One UI, corner-extra-large under the M3 theme. */
    fun radiusArtworkLarge(context: Context): Float = dimension(context, R.attr.appRadiusArtworkLarge)

    /** radius-lg: list groups and cards. */
    fun radiusLg(context: Context): Float = dimension(context, R.attr.appRadiusLg)

    /** Corners between two rows of one list group: square in One UI, 4dp in M3's segmented lists. */
    fun listInnerRadius(context: Context): Float = dimension(context, R.attr.appListInnerRadius)

    /** Space between two rows of one list group (M3 only). */
    fun listRowGap(context: Context): Float = dimension(context, R.attr.appListRowGap)

    /** Whether rows of a list group are split by hairlines (One UI) or by gaps (M3). */
    fun listDividers(context: Context): Boolean {
        val typed = TypedValue()
        return !context.theme.resolveAttribute(R.attr.appListDividers, typed, true) || typed.data != 0
    }

    /** Resolve a colour theme attribute against [context]'s theme. */
    @ColorInt
    fun color(context: Context, @AttrRes attr: Int): Int {
        val typed = TypedValue()
        context.theme.resolveAttribute(attr, typed, true)
        return if (typed.resourceId != 0) ContextCompat.getColor(context, typed.resourceId) else typed.data
    }

    private fun dimension(context: Context, @AttrRes attr: Int): Float {
        val typed = TypedValue()
        context.theme.resolveAttribute(attr, typed, true)
        return typed.getDimension(context.resources.displayMetrics)
    }
}
