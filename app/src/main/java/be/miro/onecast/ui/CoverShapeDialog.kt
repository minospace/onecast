package be.miro.onecast.ui

import android.app.Dialog
import android.os.Bundle
import android.widget.GridLayout
import android.widget.ImageView
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import androidx.preference.ListPreference
import androidx.preference.PreferenceFragmentCompat
import be.miro.onecast.R
import be.miro.onecast.appSettings
import be.miro.onecast.data.AppSettings
import be.miro.onecast.databinding.ItemCoverShapeBinding
import be.miro.onecast.podcastRepository
import be.miro.onecast.ui.player.CoverShapes
import com.bumptech.glide.Glide
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Settings → "Now playing cover shape": every shape shown on a real cover (the episode last played,
 * else the newest podcast's), rather than a list of names. A tap picks it and closes, like the
 * other pickers. Shown by the settings fragment, whose preference it sets.
 */
class CoverShapeDialog : DialogFragment() {

    private val covers = mutableListOf<ImageView>()

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val activity = requireActivity()
        val preference = (parentFragment as? PreferenceFragmentCompat)
            ?.findPreference<ListPreference>(AppSettings.KEY_COVER_SHAPE)
        val names = resources.getStringArray(R.array.cover_shape_entries)
        val keys = resources.getStringArray(R.array.cover_shape_values)
        val current = preference?.value ?: CoverShapes.DEFAULT

        covers.clear()
        val grid = GridLayout(activity).apply {
            columnCount = COLUMNS
            val side = dp(16f).toInt()
            setPadding(side, 0, side, 0)
        }
        keys.forEachIndexed { i, key ->
            // The activity's inflater: a dialog's own theme would override the app's colours.
            val item = ItemCoverShapeBinding.inflate(activity.layoutInflater, grid, false)
            item.root.layoutParams = GridLayout.LayoutParams(
                GridLayout.spec(i / COLUMNS),
                GridLayout.spec(i % COLUMNS, 1f),
            ).apply { width = 0 }
            item.shapeName.text = names[i]
            // The rounded square's corners at this size as they are on the full player's cover.
            val radius = DesignTokens.radiusArtworkLarge(activity) * ART_DP / PLAYER_ART_DP
            CoverShapes.apply(item.shapeArt, CoverShapes.resolve(key), radius)
            covers += item.shapeArt
            stylePickerItem(item.root, item.shapeName, selected = key == current)
            item.root.setOnClickListener {
                preference?.value = key
                dismiss()
            }
            grid.addView(item.root)
        }
        loadCover()
        return DialogBuilder(activity)
            .setTitle(R.string.settings_cover_shape_title)
            .setView(NestedScrollView(activity).apply { addView(grid) })
            .setNegativeButton(R.string.cancel, null)
            .create()
    }

    private fun loadCover() {
        val context = requireContext().applicationContext
        lifecycleScope.launch {
            val repository = context.podcastRepository
            val episode = repository.getEpisode(context.appSettings.lastEpisodeId)
            val art = episode?.imageUrl
                ?: episode?.let { repository.getPodcast(it.podcastId) }?.artworkUrl
                ?: repository.observePodcasts().first().firstNotNullOfOrNull { it.artworkUrl }
            covers.forEach { cover ->
                if (art == null) {
                    cover.scaleType = ImageView.ScaleType.CENTER
                    cover.setImageResource(R.drawable.ic_headphones)
                } else {
                    Glide.with(this@CoverShapeDialog).load(art).centerCrop().into(cover)
                }
            }
        }
    }

    private fun dp(value: Float) = value * resources.displayMetrics.density

    companion object {
        const val TAG = "cover_shape"
        private const val COLUMNS = 3
        private const val ART_DP = 72f

        /** About how wide the full player's cover is on a phone. */
        private const val PLAYER_ART_DP = 300f
    }
}
