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
import be.miro.onecast.ui.player.PlayerActivity
import be.miro.onecast.ui.podcast.PodcastActivity
import be.miro.onecast.ui.search.SearchActivity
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
        if (savedInstanceState == null) requestNotificationPermissionIfNeeded()
        observe()
    }

    override fun onResume() {
        super.onResume()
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
        // The Material 3 theme has an extended FAB for this instead.
        menu.findItem(R.id.action_add)?.isVisible = !Material3.isActive(this)
        return true
    }

    /**
     * Material 3 theme: "Add podcast" as an extended FAB in the bottom corner, riding above the
     * mini-player while that's showing, with room kept clear under the grid so it never covers the
     * last row.
     */
    private fun setUpAddFab() {
        if (!Material3.isActive(this)) return
        val fab = binding.addFab
        fab.visibility = View.VISIBLE
        fab.setOnClickListener { startActivity(Intent(this, SearchActivity::class.java)) }
        val margin = resources.getDimensionPixelSize(R.dimen.gutter)
        fun follow() {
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
            R.id.action_downloads -> {
                DownloadsActivity.start(this)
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
        /** Process-wide, not per-instance: the sweep only needs to happen once per app start. */
        var prunedDownloads = false
    }
}
