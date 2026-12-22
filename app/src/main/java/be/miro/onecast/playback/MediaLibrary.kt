package be.miro.onecast.playback

import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.annotation.DrawableRes
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import be.miro.onecast.R
import be.miro.onecast.data.AppSettings
import be.miro.onecast.data.Episode
import be.miro.onecast.data.Podcast
import be.miro.onecast.data.PodcastRepository
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The library as Android Auto, watches and voice assistants see it: Up Next, Downloads and
 * Podcasts → episodes, plus search and "play …" requests.
 *
 * Episodes carry the same media id the app itself plays them under (the episode id). An item that
 * comes back to be played has only that id — or just the words the user said — so [onSetMediaItems]
 * looks the episode up and starts it exactly as tapping it in the app would.
 */
@OptIn(UnstableApi::class)
class MediaLibrary(
    private val context: Context,
    private val repository: PodcastRepository,
    private val settings: AppSettings,
    private val scope: CoroutineScope,
) : MediaLibrarySession.Callback {

    /** Tells subscribed browsers when one of the top-level lists changes under them. */
    fun announceChanges(session: MediaLibrarySession) {
        fun follow(parentId: String, sizes: Flow<List<Any>>) = scope.launch {
            sizes.distinctUntilChanged().collect { session.notifyChildrenChanged(parentId, it.size, null) }
        }
        follow(QUEUE, repository.observeQueueEpisodeIds())
        follow(DOWNLOADS, repository.observeDownloadedEpisodeIds())
        // Every feed refresh rewrites the rows; only what's shown here counts as a change.
        follow(PODCASTS, repository.observePodcasts().map { all -> all.map { Triple(it.id, it.title, it.artworkUrl) } })
    }

    // ── Browsing ───────────────────────────────────────────────────────────

    override fun onGetLibraryRoot(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<MediaItem>> =
        Futures.immediateFuture(LibraryResult.ofItem(folder(ROOT, context.getString(R.string.app_name)), params))

    override fun onGetItem(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        mediaId: String,
    ): ListenableFuture<LibraryResult<MediaItem>> = future {
        val item = when (mediaId) {
            ROOT -> folder(ROOT, context.getString(R.string.app_name))
            else -> rootFolders().firstOrNull { it.mediaId == mediaId }
                ?: podcastId(mediaId)?.let { repository.getPodcast(it) }?.let(::podcastItem)
                ?: mediaId.toLongOrNull()?.let { repository.getEpisode(it) }?.let { episode ->
                    episodeItem(episode, repository.getPodcast(episode.podcastId)?.title)
                }
        }
        if (item != null) LibraryResult.ofItem(item, null)
        else LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE)
    }

    override fun onGetChildren(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = future {
        val children = when (parentId) {
            ROOT -> rootFolders().page(page, pageSize)
            QUEUE -> repository.getQueue().page(page, pageSize).map { episodeItem(it.episode, it.podcastTitle) }
            DOWNLOADS -> repository.getDownloads().page(page, pageSize).map { episodeItem(it.episode, it.podcastTitle) }
            PODCASTS -> repository.getPodcastsByTitle().page(page, pageSize).map(::podcastItem)
            else -> podcastId(parentId)?.let { repository.getPodcast(it) }?.let { episodesOf(it, page, pageSize) }
        }
        if (children != null) LibraryResult.ofItemList(children, params)
        else LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE)
    }

    /**
     * A podcast's episodes in the order the app lists them. Older browsers (Android Auto included)
     * can't page: they ask for everything at once, so that gets the first [MAX_EPISODES].
     */
    private suspend fun episodesOf(podcast: Podcast, page: Int, pageSize: Int): List<MediaItem> {
        val offset = page.toLong() * pageSize
        if (offset > Int.MAX_VALUE) return emptyList()
        return repository.getEpisodePage(
            podcast,
            includePlayed = !settings.hidePlayedEpisodes,
            limit = if (page == 0) pageSize.coerceAtMost(MAX_EPISODES) else pageSize,
            offset = offset.toInt(),
        ).map { episodeItem(it, podcast.title) }
    }

    override fun onSearch(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<Void>> = future {
        session.notifySearchResultChanged(browser, query, search(query).size, params)
        LibraryResult.ofVoid(params)
    }

    override fun onGetSearchResult(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = future {
        LibraryResult.ofItemList(search(query).page(page, pageSize), params)
    }

    private suspend fun search(query: String): List<MediaItem> {
        if (query.isBlank()) return emptyList()
        return repository.searchPodcasts(query).map(::podcastItem) +
            repository.searchEpisodes(query, MAX_SEARCH_EPISODES).map { episodeItem(it.episode, it.podcastTitle) }
    }

    // ── Playing ────────────────────────────────────────────────────────────

    /** The app's own items arrive complete, ready to play; anything else is looked up first. */
    override fun onSetMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<MediaItemsWithStartPosition> {
        if (mediaItems.all { it.localConfiguration != null }) {
            return Futures.immediateFuture(MediaItemsWithStartPosition(mediaItems, startIndex, startPositionMs))
        }
        return future {
            // One episode at a time: what follows it is Up Next's business (PlaybackService.syncUpNext).
            val requested = mediaItems.getOrNull(startIndex) ?: mediaItems.first()
            val episode = requested.mediaId.toLongOrNull()?.let { repository.getEpisode(it) }
                ?: podcastId(requested.mediaId)?.let { repository.getPodcast(it) }?.let { repository.firstEpisodeToPlay(it) }
                ?: requested.requestMetadata.searchQuery?.let { episodeForQuery(it) }
                ?: throw UnsupportedOperationException("Nothing in the library matches the request")
            val items = readyToPlay(mediaSession, episode, startPositionMs)
            repository.onEpisodeStarted(episode.id, settings.autoQueueNewer)
            items
        }
    }

    /** Adding an episode to the playlist from outside means what it does in the app: Up Next. */
    override fun onAddMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: List<MediaItem>,
    ): ListenableFuture<List<MediaItem>> {
        if (mediaItems.all { it.localConfiguration != null }) return Futures.immediateFuture(mediaItems)
        return future {
            for (item in mediaItems) {
                val episode = item.mediaId.toLongOrNull()?.let { repository.getEpisode(it) } ?: continue
                repository.addToQueue(episode.id)
            }
            emptyList()
        }
    }

    /** "Play" with nothing loaded yet — a car or headset connecting right after the phone restarted. */
    override fun onPlaybackResumption(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
    ): ListenableFuture<MediaItemsWithStartPosition> = future {
        val episode = episodeToResume() ?: throw UnsupportedOperationException("Nothing to resume")
        readyToPlay(mediaSession, episode, C.TIME_UNSET)
    }

    private suspend fun readyToPlay(
        session: MediaSession,
        episode: Episode,
        startPositionMs: Long,
    ): MediaItemsWithStartPosition {
        val podcast = repository.getPodcast(episode.podcastId)
        val player = session.player
        val alreadyLoaded = MediaItems.episodeId(player.currentMediaItem) == episode.id &&
            player.playbackState != Player.STATE_ENDED
        val loadVideo = VideoMode.startFresh(player, episode.hasVideo, settings.preloadVideo)
        val startAt = when {
            startPositionMs != C.TIME_UNSET -> startPositionMs
            // Asked for what's already on: carry on from here, the saved position is seconds behind.
            alreadyLoaded -> player.currentPosition
            episode.isPlayed -> 0L
            else -> episode.positionMs
        }
        return MediaItemsWithStartPosition(listOf(MediaItems.fromEpisode(episode, podcast, loadVideo)), 0, startAt)
    }

    private suspend fun episodeToResume(): Episode? =
        repository.getEpisode(settings.lastEpisodeId) ?: repository.peekNextId()?.let { repository.getEpisode(it) }

    /**
     * "Play <podcast>" or "play <episode>"; just "play" carries on. Assistants tend to pass the
     * sentence along as it was said, so "podcast" and then a leading "the" are dropped when nothing
     * matches with them.
     */
    private suspend fun episodeForQuery(query: String): Episode? {
        if (query.isBlank()) return episodeToResume()
        val bare = query.replace(Regex("\\bpodcast\\b", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("\\s+"), " ").trim()
        val barest = bare.replace(Regex("^the ", RegexOption.IGNORE_CASE), "")
        for (words in listOf(query, bare, barest).filter { it.isNotBlank() }.distinct()) {
            repository.searchPodcasts(words).firstNotNullOfOrNull { repository.firstEpisodeToPlay(it) }
                ?.let { return it }
            repository.searchEpisodes(words, 1).firstOrNull()?.let { return it.episode }
        }
        return null
    }

    // ── Items ──────────────────────────────────────────────────────────────

    private fun rootFolders(): List<MediaItem> = listOf(
        folder(QUEUE, context.getString(R.string.queue_title), R.drawable.ic_library_queue),
        folder(DOWNLOADS, context.getString(R.string.downloads_title), R.drawable.ic_download),
        folder(
            PODCASTS, context.getString(R.string.library_podcasts), R.drawable.ic_library_podcasts,
            // Podcasts are recognised by their covers, as on the home screen.
            Bundle().apply {
                putInt(
                    MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE,
                    MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM,
                )
            },
        ),
    )

    private fun folder(id: String, title: String, @DrawableRes icon: Int? = null, extras: Bundle? = null): MediaItem {
        val metadata = MediaMetadata.Builder()
            .setTitle(title)
            .setIsBrowsable(true)
            .setIsPlayable(false)
            .setMediaType(
                if (id == PODCASTS) MediaMetadata.MEDIA_TYPE_FOLDER_PODCASTS else MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
            )
            .setExtras(extras)
        if (icon != null) {
            val name = context.resources.getResourceEntryName(icon)
            metadata.setArtworkUri(Uri.parse("android.resource://${context.packageName}/drawable/$name"))
        }
        return MediaItem.Builder().setMediaId(id).setMediaMetadata(metadata.build()).build()
    }

    private fun podcastItem(podcast: Podcast): MediaItem = MediaItem.Builder()
        .setMediaId(PODCAST_PREFIX + podcast.id)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(podcast.title)
                .setArtist(podcast.author)
                .setArtworkUri(podcast.artworkUrl?.let { ArtworkProvider.forPodcast(context, podcast.id) })
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setMediaType(MediaMetadata.MEDIA_TYPE_PODCAST)
                .build(),
        )
        .build()

    private fun episodeItem(episode: Episode, podcastTitle: String?): MediaItem {
        val progress = if (episode.durationMs > 0) {
            (episode.positionMs.toDouble() / episode.durationMs).coerceIn(0.0, 1.0)
        } else {
            0.0
        }
        val status = when {
            episode.isPlayed -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_FULLY_PLAYED
            episode.positionMs > 0 -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_PARTIALLY_PLAYED
            else -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_NOT_PLAYED
        }
        return MediaItem.Builder()
            .setMediaId(episode.id.toString())
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(episode.title)
                    .setArtist(podcastTitle)
                    .setArtworkUri(ArtworkProvider.forEpisode(context, episode.id))
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE)
                    .setExtras(
                        Bundle().apply {
                            putInt(MediaConstants.EXTRAS_KEY_COMPLETION_STATUS, status)
                            putDouble(MediaConstants.EXTRAS_KEY_COMPLETION_PERCENTAGE, progress)
                        },
                    )
                    .build(),
            )
            .build()
    }

    private fun podcastId(mediaId: String): Long? =
        if (mediaId.startsWith(PODCAST_PREFIX)) mediaId.removePrefix(PODCAST_PREFIX).toLongOrNull() else null

    private fun <T> List<T>.page(page: Int, pageSize: Int): List<T> {
        val from = page.toLong() * pageSize
        if (from >= size) return emptyList()
        return subList(from.toInt(), minOf(from + pageSize, size.toLong()).toInt())
    }

    /** Media3 calls back on the main thread and wants a future; [scope] is the service's, also main. */
    private fun <T> future(block: suspend () -> T): ListenableFuture<T> {
        val future = SettableFuture.create<T>()
        scope.launch {
            try {
                future.set(block())
            } catch (e: CancellationException) {
                future.cancel(false)
                throw e
            } catch (e: Exception) {
                future.setException(e)
            }
        }
        return future
    }

    private companion object {
        const val ROOT = "root"
        const val QUEUE = "queue"
        const val DOWNLOADS = "downloads"
        const val PODCASTS = "podcasts"
        const val PODCAST_PREFIX = "podcast/"
        const val MAX_EPISODES = 300
        const val MAX_SEARCH_EPISODES = 50
    }
}
