package be.miro.onecast

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import be.miro.onecast.ui.Material3
import android.content.Context
import android.content.SharedPreferences
import be.miro.onecast.data.AppDatabase
import be.miro.onecast.data.AppSettings
import be.miro.onecast.data.BackupManager
import be.miro.onecast.data.OpmlManager
import be.miro.onecast.data.PodcastRepository
import be.miro.onecast.download.DownloadStore
import be.miro.onecast.download.EpisodeDownloader
import be.miro.onecast.local.LocalMediaStore
import be.miro.onecast.refresh.FeedRefreshWorker
import be.miro.onecast.update.AppUpdates
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.Cache
import okhttp3.OkHttpClient
import java.io.File

/** Process-wide singletons (lightweight manual DI). */
class OnecastApp : Application() {

    private val database by lazy { AppDatabase.get(this) }

    override fun onCreate() {
        super.onCreate()
        // Material 3 theme, every screen: the large app bar's start-aligned title, the press motion
        // on its buttons, and M3 dialogs for dialog fragments (Settings' pickers), whose dialogs
        // are built inside the library rather than through DialogBuilder.
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                Material3.styleAppBar(activity)
                Material3.decorate(activity)
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                (activity as? FragmentActivity)?.supportFragmentManager
                    ?.registerFragmentLifecycleCallbacks(dialogFragments, true)
            }
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        syncBackgroundRefresh()
        getSharedPreferences(AppSettings.PREFS_NAME, MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(refreshSetting)
    }

    /** Follows the setting wherever it's changed from: Settings, or a restored backup. */
    private val refreshSetting = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == AppSettings.KEY_BACKGROUND_REFRESH) syncBackgroundRefresh()
    }

    /** Off the main thread: the first call opens WorkManager's own database. */
    private fun syncBackgroundRefresh() {
        appScope.launch(Dispatchers.Default) { FeedRefreshWorker.sync(this@OnecastApp) }
    }

    /** Finishes a dialog fragment's dialog as an M3 one once it's showing (see Material3.styleDialog). */
    private val dialogFragments = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentStarted(fm: FragmentManager, f: Fragment) {
            (f as? DialogFragment)?.dialog?.let(Material3::styleDialog)
        }
    }

    private val downloadStore by lazy { DownloadStore(this) }

    private val localStore by lazy { LocalMediaStore(this) }

    val repository by lazy {
        PodcastRepository(
            database.podcastDao(),
            database.episodeDao(),
            database.queueDao(),
            database.listeningDao(),
            database.bookmarkDao(),
            downloadStore,
            localStore,
            // A disk cache lets feed refreshes ask "changed since last time?" and get a tiny 304
            // back instead of re-downloading every feed in full (see FeedFetcher.fetchIfChanged).
            OkHttpClient.Builder()
                .cache(Cache(File(cacheDir, "http"), HTTP_CACHE_BYTES))
                .build(),
        )
    }

    val settings by lazy { AppSettings.create(this) }

    val backups by lazy {
        BackupManager(database, getSharedPreferences(AppSettings.PREFS_NAME, MODE_PRIVATE))
    }

    val opml by lazy { OpmlManager(database) }

    val downloads by lazy { EpisodeDownloader(this, repository, downloadStore) }

    val updates by lazy { AppUpdates(this, settings, appScope) }

    /**
     * For work the user started that must finish even if they leave the screen it was started from
     * (e.g. importing audio files) — an activity's scope would cancel it halfway through.
     */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private companion object {
        const val HTTP_CACHE_BYTES = 50L * 1024 * 1024
    }
}

/** Convenience accessor for the shared repository from any Context. */
val Context.podcastRepository: PodcastRepository
    get() = (applicationContext as OnecastApp).repository

/** Convenience accessor for the shared app settings from any Context. */
val Context.appSettings: AppSettings
    get() = (applicationContext as OnecastApp).settings

/** Convenience accessor for the shared episode downloader from any Context. */
val Context.episodeDownloads: EpisodeDownloader
    get() = (applicationContext as OnecastApp).downloads

/** Convenience accessor for backup export/import from any Context. */
val Context.backups: BackupManager
    get() = (applicationContext as OnecastApp).backups

/** Convenience accessor for OPML subscription import/export from any Context. */
val Context.opml: OpmlManager
    get() = (applicationContext as OnecastApp).opml

/** Convenience accessor for updating the app from GitHub from any Context. */
val Context.appUpdates: AppUpdates
    get() = (applicationContext as OnecastApp).updates
