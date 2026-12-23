package be.miro.onecast.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import be.miro.onecast.R
import be.miro.onecast.appUpdates
import be.miro.onecast.databinding.ActivityMainBinding
import be.miro.onecast.ui.downloads.DownloadsActivity
import be.miro.onecast.ui.newepisodes.NewEpisodesActivity
import be.miro.onecast.ui.player.PlayerActivity
import be.miro.onecast.ui.podcast.PodcastActivity
import be.miro.onecast.ui.queue.QueueSheet
import be.miro.onecast.ui.search.SearchActivity
import be.miro.onecast.ui.stats.StatsActivity
import be.miro.onecast.ui.subscriptions.PodcastGridAdapter
import kotlinx.coroutines.launch

/** Home: the grid of subscribed podcasts. */
class MainActivity : MediaActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: PodcastGridAdapter

    private val requestNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /** Registered up front: it waits on the "Install unknown apps" screen to come back. */
    private val updatePrompt = UpdatePrompt(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val spanCount = (resources.configuration.screenWidthDp / 120).coerceAtLeast(2)
        adapter = PodcastGridAdapter { PodcastActivity.start(this, it.id) }
        binding.podcastGrid.layoutManager = GridLayoutManager(this, spanCount)
        binding.podcastGrid.adapter = adapter

        binding.miniPlayer.bind(playerConnection) { openPlayer() }
        binding.miniPlayer.reserveSpaceIn(binding.podcastGrid)
        setUpAddFab()
        playerConnection.onUpdate = { binding.miniPlayer.refresh(playerConnection) }

        // Only on a fresh start: a rotation or theme recreate would otherwise ask again right after
        // the user said no.
        if (savedInstanceState == null) {
            requestNotificationPermissionIfNeeded()
            handleShortcut()
        }
        observe()
    }

    /**
     * A launcher shortcut (res/xml/shortcuts.xml). Android starts those in a fresh task, so they only
     * ever arrive in onCreate; reopening the app from Recents replays the intent, which isn't one.
     */
    private fun handleShortcut() {
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        when (intent.action) {
            ACTION_RESUME ->
                // The service has the last episode loaded (or loads it when it starts).
                if (settings.lastEpisodeId >= 0) playerConnection.play()
                else showMessage(this, R.string.shortcut_nothing_to_resume)
            ACTION_UP_NEXT -> QueueSheet.show(this)
        }
    }

    override fun onResume() {
        super.onResume()
        renderAddFab()
        lifecycleScope.launch {
            // With auto-queue on, the episode after the current one belongs in Up Next. Checked
            // before the refresh (instant) and again after it, in case the refresh brought it in.
            val current = settings.lastEpisodeId
            val queueNext = settings.autoQueueNewer && current != -1L
            if (queueNext) repository.ensureNextEpisodeQueued(current)
            repository.refreshStalePodcasts()
            if (queueNext) repository.ensureNextEpisodeQueued(current)
            // Once per process: clear out download files left behind by an unsubscribe or a crash,
            // and forget downloads whose file is gone.
            if (!prunedDownloads) {
                prunedDownloads = true
                repository.pruneDownloads { downloads.activePaths() }
                // Likewise: an update that has just been installed leaves its APK behind.
                appUpdates.installer.cleanUp()
            }
        }
        // Separate from the work above, so a slow feed refresh doesn't hold up the snackbar.
        lifecycleScope.launch {
            val update = appUpdates.dailyCheck() ?: return@launch
            updatePrompt.announce(binding.root, binding.miniPlayer, update)
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.home, menu)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        // The Material 3 theme has an extended FAB for this instead; with that switched off in
        // Settings, adding a podcast moves into the More options menu.
        menu.findItem(R.id.action_add)?.let { add ->
            add.isVisible = !showsAddFab
            if (Material3.isActive(this)) add.setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        }
        return super.onPrepareOptionsMenu(menu)
    }

    private val showsAddFab: Boolean
        get() = Material3.isActive(this) && settings.showAddButton

    /** Follow Settings → "Add podcast button", which may have changed since this screen was left. */
    private fun renderAddFab() {
        if (!Material3.isActive(this)) return
        val shown = showsAddFab
        binding.addFab.visibility = if (shown) View.VISIBLE else View.GONE
        if (!shown) binding.miniPlayer.extraSpace = 0
        binding.emptyHint.setText(if (shown) R.string.home_empty_hint else R.string.home_empty_hint_menu)
        invalidateOptionsMenu()
    }

    /**
     * Material 3 theme: "Add podcast" as an extended FAB in the bottom corner, riding above the
     * mini-player while that's showing, with room kept clear under the grid so it never covers the
     * last row.
     */
    private fun setUpAddFab() {
        if (!Material3.isActive(this)) return
        val fab = binding.addFab
        fab.setOnClickListener { startActivity(Intent(this, SearchActivity::class.java)) }
        val margin = resources.getDimensionPixelSize(R.dimen.gutter)
        fun follow() {
            if (fab.visibility != View.VISIBLE) return
            val mini = binding.miniPlayer
            fab.translationY = if (mini.visibility == View.VISIBLE) -mini.height.toFloat() else 0f
            binding.miniPlayer.extraSpace = fab.height + margin
        }
        binding.miniPlayer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> follow() }
        fab.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> follow() }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_add -> {
                startActivity(Intent(this, SearchActivity::class.java))
                true
            }
            R.id.action_new_episodes -> {
                NewEpisodesActivity.start(this)
                true
            }
            R.id.action_downloads -> {
                DownloadsActivity.start(this)
                true
            }
            R.id.action_stats -> {
                StatsActivity.open(this)
                true
            }
            R.id.action_settings -> {
                startActivity(Intent(this, SettingsActivity::class.java))
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    /** Open the full player, growing the artwork out of the mini-player as a shared element. */
    private fun openPlayer() {
        val intent = Intent(this, PlayerActivity::class.java)
        intent.sourceBounds = binding.miniPlayer.artScreenBounds()
        val options = ActivityOptionsCompat.makeSceneTransitionAnimation(
            this, binding.miniPlayer.artView, "player_art",
        )
        startActivity(intent, options.toBundle())
    }

    private fun observe() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                repository.observePodcasts().collect { podcasts ->
                    adapter.submit(podcasts)
                    binding.emptyView.visibility = if (podcasts.isEmpty()) View.VISIBLE else View.GONE
                }
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private companion object {
        // Also spelled out in res/xml/shortcuts.xml.
        const val ACTION_RESUME = "be.miro.onecast.action.RESUME"
        const val ACTION_UP_NEXT = "be.miro.onecast.action.UP_NEXT"

        /** Process-wide, not per-instance: the sweep only needs to happen once per app start. */
        var prunedDownloads = false
    }
}
