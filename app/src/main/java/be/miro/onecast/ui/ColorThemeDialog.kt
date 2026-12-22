package be.miro.onecast.ui

import android.app.Dialog
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.widget.GridLayout
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.DialogFragment
import be.miro.onecast.R
import be.miro.onecast.appSettings
import be.miro.onecast.databinding.ItemColorThemeBinding

/**
 * Settings → "Colour theme": every [ColorTheme] as a swatch of the accent it gives. A tap picks it,
 * closes and rebuilds the screen in the new colour.
 */
class ColorThemeDialog : DialogFragment() {

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val activity = requireActivity()
        val density = resources.displayMetrics.density
        val current = ColorTheme.current(activity)
        val grid = GridLayout(activity).apply {
            columnCount = COLUMNS
            val side = (16 * density).toInt()
            // Room between the title and the outline of a choice in the first row.
            setPadding(side, side / 2, side, 0)
        }
        ColorTheme.entries.forEachIndexed { i, colour ->
            // The activity's inflater: a dialog's own theme would override the app's colours.
            val item = ItemColorThemeBinding.inflate(activity.layoutInflater, grid, false)
            item.root.layoutParams = GridLayout.LayoutParams(
                GridLayout.spec(i / COLUMNS),
                GridLayout.spec(i % COLUMNS, 1f),
            ).apply { width = 0 }
            item.colorName.setText(colour.label)
            item.colorSwatch.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(colour.preview(activity))
            }
            stylePickerItem(item.root, item.colorName, selected = colour == current)
            item.root.setOnClickListener {
                dismiss()
                if (colour == current) return@setOnClickListener
                activity.appSettings.colorTheme = colour.key
                // After the dismissal, or the rebuilt screen would bring the dialog back.
                activity.window.decorView.post { activity.recreate() }
            }
            grid.addView(item.root)
        }
        return DialogBuilder(activity)
            .setTitle(R.string.settings_color_theme_title)
            .setView(NestedScrollView(activity).apply { addView(grid) })
            .setNegativeButton(R.string.cancel, null)
            .create()
    }

    companion object {
        const val TAG = "color_theme"
        private const val COLUMNS = 3
    }
}
