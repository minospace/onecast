package be.miro.onecast.ui

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import be.miro.onecast.R
import be.miro.onecast.appSettings
import be.miro.onecast.data.AppSettings
import be.miro.onecast.data.PodcastRepository
import be.miro.onecast.download.EpisodeDownloader
import be.miro.onecast.download.isOnMobileData
import be.miro.onecast.episodeDownloads
import be.miro.onecast.playback.PlayerConnection
import be.miro.onecast.podcastRepository

/** Base activity that owns a lifecycle-bound [PlayerConnection] and exposes the repository. */
abstract class MediaActivity : AppCompatActivity() {

    // Internal rather than protected: sheets hosted by these activities (e.g. QueueSheet) drive the
    // same controller.
    internal lateinit var playerConnection: PlayerConnection
        private set

    protected val repository: PodcastRepository get() = podcastRepository

    protected val settings: AppSettings get() = appSettings

    protected val downloads: EpisodeDownloader get() = episodeDownloads

    /**
     * Starts a download the user asked for. On mobile data it asks first, unless Settings →
     * "Download on Wi-Fi only" is off; [onStarted] runs once it's really on its way.
     */
    protected fun enqueueDownload(episodeId: Long, includeVideo: Boolean, onStarted: () -> Unit = {}) {
        if (!settings.wifiOnlyDownloads || !isOnMobileData(this)) {
            downloads.enqueue(episodeId, includeVideo)
            onStarted()
            return
        }
        DialogBuilder(this)
            .setTitle(R.string.download_mobile_title)
            .setMessage(R.string.download_mobile_message)
            .setPositiveButton(R.string.downloads_download) { _, _ ->
                downloads.enqueue(episodeId, includeVideo, mobileDataAllowed = true)
                onStarted()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /**
     * Deletes an episode's download without pulling the rug out from under the player: if it's the
     * episode playing, playback moves to the stream first (a local episode has none, so it stops).
     */
    protected suspend fun deleteDownloadKeepingPlayback(episodeId: Long) {
        if (playerConnection.isCurrent(episodeId)) moveCurrentOffDownload()
        repository.deleteDownload(episodeId)
    }

    /** As [deleteDownloadKeepingPlayback], before every feed download is deleted. */
    protected suspend fun deleteAllDownloadsKeepingPlayback() {
        moveCurrentOffDownload(localStops = false)
        repository.deleteAllDownloads()
    }

    /** Unsubscribing deletes the podcast's episodes and files; stop the player if it's one of them. */
    protected suspend fun stopIfPlayingFrom(podcastId: Long) {
        val id = playerConnection.currentEpisodeId() ?: return
        if (repository.getEpisode(id)?.podcastId == podcastId) playerConnection.clear()
    }

    private suspend fun moveCurrentOffDownload(localStops: Boolean = true) {
        val id = playerConnection.currentEpisodeId() ?: return
        val episode = repository.getEpisode(id) ?: return
        if (episode.downloadPath == null) return
        val podcast = repository.getPodcast(episode.podcastId)
        if (podcast?.isLocal == true) {
            if (localStops) playerConnection.clear()
        } else {
            playerConnection.continueFromStream(episode, podcast)
        }
    }

    private var amoledApplied = false
    private var themeApplied = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Before any subclass calls setContentView: the accent overlay only reaches views that are
        // inflated after it's layered onto the theme.
        ExpressiveTheme.apply(this)
        themeApplied = ExpressiveTheme.signature(this)
        playerConnection = PlayerConnection(this, lifecycle)
        // Baseline for the onResume check below, so it fires only when the setting actually
        // changes while we're in the back stack (the group surfaces are painted at inflation).
        amoledApplied = AmoledTheme.isActive(this)
    }

    override fun onResume() {
        super.onResume()
        // Either theming setting may have been toggled (e.g. on the Settings screen) while this
        // activity sat in the back stack; rebuild so the new background/accent takes effect.
        if (AmoledTheme.isActive(this) != amoledApplied ||
            ExpressiveTheme.signature(this) != themeApplied
        ) {
            recreate()
        }
    }
}
