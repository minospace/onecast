package be.miro.onecast.ui.stats

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import be.miro.onecast.R
import be.miro.onecast.data.PodcastTotal
import be.miro.onecast.databinding.ActivityStatsBinding
import be.miro.onecast.databinding.ItemStatsPodcastBinding
import be.miro.onecast.playback.EpochDay
import be.miro.onecast.podcastRepository
import be.miro.onecast.ui.AmoledTheme
import be.miro.onecast.ui.DesignTokens
import be.miro.onecast.ui.ExpressiveTheme
import be.miro.onecast.ui.Format
import be.miro.onecast.ui.GroupedListDecoration
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.bitmap.CenterCrop
import com.bumptech.glide.load.resource.bitmap.RoundedCorners
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Listening stats: the last week as a chart, all-time totals (time listened, time saved, streak) and
 * the most listened-to podcasts. Everything is measured on the phone by the playback service (see
 * [be.miro.onecast.playback.ListeningTracker]) and stays there.
 */
class StatsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityStatsBinding
    private var amoledApplied = false
    private var themeApplied = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ExpressiveTheme.apply(this)
        binding = ActivityStatsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.toolbarLayout.setNavigationButtonAsBack()
        amoledApplied = AmoledTheme.isActive(this)
        themeApplied = ExpressiveTheme.signature(this)

        GroupedListDecoration.applySingleRow(binding.weekCard)
        GroupedListDecoration.applyGroup(
            listOf(binding.listenedRow, binding.speedRow, binding.silenceRow, binding.streakRow),
            listOf(binding.divider1, binding.divider2, binding.divider3),
        )

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                podcastRepository.observeListeningDays()
                    .combine(podcastRepository.observeTopPodcasts(TOP_PODCASTS)) { days, top -> days to top }
                    .collect { (days, top) ->
                        val stats = ListeningStats.from(days, EpochDay.of(System.currentTimeMillis()))
                        val empty = stats.totalMs == 0L
                        binding.emptyView.visibility = if (empty) View.VISIBLE else View.GONE
                        binding.content.visibility = if (empty) View.GONE else View.VISIBLE
                        render(stats)
                        renderTop(top)
                    }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (AmoledTheme.isActive(this) != amoledApplied || ExpressiveTheme.signature(this) != themeApplied) {
            recreate()
        }
    }

    private fun render(stats: ListeningStats) {
        binding.weekTotal.text = time(stats.weekMs)
        binding.weekChart.submit(stats.week)
        binding.listenedValue.text = time(stats.totalMs)
        binding.speedValue.text = time(stats.speedSavedMs)
        binding.silenceValue.text = time(stats.silenceSavedMs)
        binding.streakValue.text = resources.getQuantityString(R.plurals.stats_streak_days, stats.streak, stats.streak) +
            " · " + resources.getQuantityString(R.plurals.stats_streak_longest, stats.longestStreak, stats.longestStreak)
    }

    private fun renderTop(top: List<PodcastTotal>) {
        val list = binding.topList
        list.removeAllViews()
        val rows = mutableListOf<View>()
        val dividers = mutableListOf<View>()
        val gutter = resources.getDimensionPixelSize(R.dimen.gutter)
        top.forEachIndexed { i, podcast ->
            if (i > 0) {
                val divider = View(this)
                val params = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    resources.displayMetrics.density.toInt().coerceAtLeast(1),
                )
                params.marginStart = gutter
                params.marginEnd = gutter
                list.addView(divider, params)
                dividers += divider
            }
            val row = ItemStatsPodcastBinding.inflate(layoutInflater, list, false)
            row.statsTitle.text = podcast.title
            row.statsTime.text = time(podcast.listenedMs)
            Glide.with(this)
                .load(podcast.artworkUrl)
                .transform(CenterCrop(), RoundedCorners(DesignTokens.radiusSm(this).toInt()))
                .placeholder(R.drawable.bg_art_placeholder)
                .error(R.drawable.bg_art_placeholder)
                .into(row.statsArt)
            list.addView(row.root)
            rows += row.root
        }
        GroupedListDecoration.applyGroup(rows, dividers)
    }

    private fun time(ms: Long): String = Format.durationLabel(ms).ifEmpty { getString(R.string.stats_no_time) }

    companion object {
        private const val TOP_PODCASTS = 5

        fun open(context: Context) {
            context.startActivity(Intent(context, StatsActivity::class.java))
        }
    }
}
