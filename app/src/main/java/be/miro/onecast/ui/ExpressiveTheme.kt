package be.miro.onecast.ui

import android.app.Activity
import android.content.Context
import android.util.TypedValue
import androidx.annotation.ColorInt
import be.miro.onecast.R
import be.miro.onecast.appSettings

/**
 * The app's optional looks, layered over the One UI 9 Style base theme at runtime:
 *
 *  - **Material 3 theme** (Settings → "Material 3 theme"): the Material 3 design system in place of
 *    One UI 9 Style — M3 colour roles for the page, cards, text, dividers and accent, and the M3
 *    corner scale (`ThemeOverlay.Onecast.Material3`). On Android 12+ the colours come from the
 *    wallpaper. It includes the accent below, so it supersedes it.
 *  - **Material You colours** (Settings → "Material You colours"): only the *accent* moves to the
 *    Material 3 Expressive palette; the page and group surfaces stay the design system's neutrals
 *    (`ThemeOverlay.Onecast.Expressive`).
 *
 * Both compose with [AmoledTheme]. Everything that varies is reachable through theme attributes
 * (`?attr/colorPrimary`, `?attr/appPrimaryText`, `?attr/appSurface` … see attrs.xml and
 * [DesignTokens]), so an overlay is enough. Call [apply] from `Activity.onCreate` *before*
 * `setContentView`; a theme change after inflation would leave the already-inflated views (and the
 * window background) on the old colours.
 */
object ExpressiveTheme {

    /** True when the accent is Material You — on its own, or as part of the Material 3 theme. */
    fun isActive(context: Context): Boolean =
        context.appSettings.expressiveColor || isMaterial3(context)

    /** True when the user switched the whole app to the Material 3 theme. */
    fun isMaterial3(context: Context): Boolean = context.appSettings.material3Theme

    /**
     * Identifies the look [apply] gives an activity, so a screen in the back stack can tell it has
     * gone stale (`recreate()` from `onResume` when this differs from what it was created with).
     */
    fun signature(context: Context): Int = when {
        isMaterial3(context) -> 2
        context.appSettings.expressiveColor -> 1
        else -> 0
    }

    /** Layer the chosen look over [activity]'s theme. No-op for the default One UI look. */
    fun apply(activity: Activity) {
        if (isMaterial3(activity)) {
            val theme = activity.theme
            theme.applyStyle(R.style.ThemeOverlay_Onecast_Material3, true)
            // The full player keeps its transparent window (it's dragged away to reveal the screen
            // behind), so only an opaque window takes the page colour.
            val translucent = TypedValue().let {
                theme.resolveAttribute(android.R.attr.windowIsTranslucent, it, true) && it.data != 0
            }
            if (!translucent) theme.applyStyle(R.style.ThemeOverlay_Onecast_Material3_Window, true)
            // Pure black in M3 turns the page black as well as the cards (the One UI dark page
            // already is black).
            if (AmoledTheme.isActive(activity)) {
                theme.applyStyle(R.style.ThemeOverlay_Onecast_Material3_PureBlack, true)
                if (!translucent) theme.applyStyle(R.style.ThemeOverlay_Onecast_Material3_PureBlack_Window, true)
            }
        } else if (isActive(activity)) {
            activity.setTheme(R.style.ThemeOverlay_Onecast_Expressive)
        }
    }

    /**
     * The current accent, resolved from the theme rather than [R.color.app_primary], so it follows
     * the overlay when it's applied. For code that paints an accent by hand instead of through an
     * `?attr/colorPrimary` reference in XML.
     */
    @ColorInt
    fun accent(context: Context): Int = DesignTokens.color(context, androidx.appcompat.R.attr.colorPrimary)

    /**
     * The accent for *text* (the design system's primary-text): links, live values, the playing
     * episode. Lighter than [accent] in dark mode, where the fill blue is too dark to read.
     */
    @ColorInt
    fun accentText(context: Context): Int = DesignTokens.color(context, R.attr.appPrimaryText)
}
