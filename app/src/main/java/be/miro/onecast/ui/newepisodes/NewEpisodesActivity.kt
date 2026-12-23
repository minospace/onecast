package be.miro.onecast.ui.newepisodes

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.appcompat.widget.PopupMenu
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import be.miro.onecast.R
import be.miro.onecast.data.NewEpisode
import be.miro.onecast.databinding.ActivityNewEpisodesBinding
import be.miro.onecast.ui.Format
import be.miro.onecast.ui.GroupedListDecoration
import be.miro.onecast.ui.MediaActivity
import be.miro.onecast.ui.player.PlayerActivity
import be.miro.onecast.ui.podcast.PodcastActivity
import be.miro.onecast.ui.showUndo
import kotlinx.coroutines.launch

/** What's left to hear across every subscription, newest first, to queue or tick off quickly. */
class NewEpisodesActivity : MediaActivity() {

    private lateinit var binding: ActivityNewEpisodesBinding
    private lateinit var adapter: NewEpisodesAdapter

    /** Null until the first read, so the empty state doesn't flash by while it loads. */
    private var episodes: List<NewEpisode>? = null
    private var queuedIds: Set<Long> = emptySet()
    private var currentId: Long? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityNewEpisodesBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.toolbarLayout.setNavigationButtonAsBack()

        adapter = NewEpisodesAdapter(
            onPlay = ::play,
            onToggleQueued = ::toggleQueued,
            onMarkPlayed = ::markPlayed,
            onLongPress = ::showMenu,
        )
        binding.episodeList.layoutManager = LinearLayoutManager(this)
        binding.episodeList.adapter = adapter
        // Hairlines start past the artwork: row padding + 52dp art + 16dp gap.
        val dividerInset = resources.getDimensionPixelSize(R.dimen.row_padding_horizontal) +
            ((52 + 16) * resources.displayMetrics.density).toInt()
        binding.episodeList.addItemDecoration(GroupedListDecoration(this, dividerInset) { EPISODE_GROUP })

        binding.miniPlayer.bind(playerConnection) { openPlayer() }
        binding.miniPlayer.reserveSpaceIn(binding.episodeList)
        playerConnection.onUpdate = {
            binding.miniPlayer.refresh(playerConnection)
            val id = playerConnection.currentEpisodeId()
            if (id != currentId) {
                currentId = id
                render()
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    repository.observeUnplayed().collect {
                        episodes = it
                        render()
                    }
                }
                launch {
                    repository.observeQueueEpisodeIds().collect {
                        queuedIds = it.toHashSet()
                        render()
                    }
                }
            }
        }
    }

    private fun render() {
        val episodes = episodes ?: return
        adapter.submitList(
            episodes.map { NewEpisodesAdapter.Row(it, meta(it), queued = it.id in queuedIds) },
        )
        binding.emptyView.visibility = if (episodes.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun meta(episode: NewEpisode): String {
        val left = if (episode.positionMs > 0) episode.durationMs - episode.positionMs else 0L
        return listOf(
            if (episode.id == currentId) getString(R.string.now_playing) else "",
            Format.relativeDate(episode.pubDate),
            if (left > 0) getString(R.string.podcast_remaining_time, Format.durationLabel(left))
            else Format.durationLabel(episode.durationMs),
            // Last: the longest part, and the cover says it too when it doesn't fit.
            episode.podcastTitle,
        ).filter { it.isNotBlank() }.joinToString("  ·  ")
    }

    private fun play(item: NewEpisode) {
        lifecycleScope.launch {
            val episode = repository.getEpisode(item.id) ?: return@launch
            val podcast = repository.getPodcast(episode.podcastId)
            playerConnection.loadEpisode(episode, podcast, episode.positionMs)
            repository.onEpisodeStarted(episode.id, settings.autoQueueNewer)
        }
    }

    private fun toggleQueued(row: NewEpisodesAdapter.Row) {
        if (row.queued) {
            queueChange(row.episode.id, R.string.queue_removed) { repository.removeFromQueue(it) }
        } else {
            queueChange(row.episode.id, R.string.queue_added) { repository.addToQueue(it) }
        }
    }

    private fun markPlayed(item: NewEpisode) {
        lifecycleScope.launch {
            val before = repository.getEpisode(item.id) ?: return@launch
            repository.setPlayed(item.id, true)
            undoable(R.string.marked_played) {
                repository.restorePlayedState(item.id, before.isPlayed, before.positionMs)
            }
        }
    }

    private fun showMenu(row: NewEpisodesAdapter.Row, anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, MENU_PLAY_NEXT, 0, R.string.queue_play_next)
        popup.menu.add(0, MENU_GO_TO_PODCAST, 1, R.string.go_to_podcast)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_PLAY_NEXT -> queueChange(row.episode.id, R.string.queue_added_next) { repository.playNext(it) }
                MENU_GO_TO_PODCAST -> PodcastActivity.start(this, row.episode.podcastId)
            }
            true
        }
        popup.show()
    }

    /** Change Up Next, then offer to undo it — putting the episode back exactly where it was. */
    private fun queueChange(episodeId: Long, message: Int, action: suspend (Long) -> Unit) {
        lifecycleScope.launch {
            val before = repository.queueSlot(episodeId)
            action(episodeId)
            undoable(message) { repository.restoreQueueSlot(episodeId, before) }
        }
    }

    private fun undoable(message: Int, undo: suspend () -> Unit) {
        showUndo(binding.root, getString(message), anchor = binding.miniPlayer) {
            lifecycleScope.launch { undo() }
        }
    }

    private fun openPlayer() {
        val intent = Intent(this, PlayerActivity::class.java)
        intent.sourceBounds = binding.miniPlayer.artScreenBounds()
        val options = ActivityOptionsCompat.makeSceneTransitionAnimation(
            this, binding.miniPlayer.artView, "player_art",
        )
        startActivity(intent, options.toBundle())
    }

    companion object {
        private const val EPISODE_GROUP = "episodes"
        private const val MENU_PLAY_NEXT = 1
        private const val MENU_GO_TO_PODCAST = 2

        fun start(context: Context) {
            context.startActivity(Intent(context, NewEpisodesActivity::class.java))
        }
    }
}
