package be.miro.onecast.data

import android.net.Uri
import be.miro.onecast.download.DownloadStore
import be.miro.onecast.feed.ChaptersClient
import be.miro.onecast.feed.FeedFetcher
import be.miro.onecast.feed.ItunesSearchClient
import be.miro.onecast.feed.ParsedFeed
import be.miro.onecast.feed.PodcastSearchResult
import be.miro.onecast.feed.Transcript
import be.miro.onecast.feed.TranscriptParser
import be.miro.onecast.local.LocalMediaStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import android.util.LruCache
import java.io.File
import java.util.UUID

/** Single source of truth: wraps the DAOs and the network feed/search clients. */
class PodcastRepository(
    private val podcastDao: PodcastDao,
    private val episodeDao: EpisodeDao,
    private val queueDao: QueueDao,
    private val listeningDao: ListeningDao,
    private val bookmarkDao: BookmarkDao,
    private val downloadStore: DownloadStore,
    private val localStore: LocalMediaStore,
    private val httpClient: OkHttpClient = OkHttpClient(),
) {
    private val feedFetcher = FeedFetcher(httpClient)
    private val itunes = ItunesSearchClient(httpClient)
    private val chaptersClient = ChaptersClient(httpClient)

    /** Held while [refreshStalePodcasts] runs, so overlapping calls don't fetch every feed twice. */
    private val staleRefresh = Mutex()

    /** Held while [addLocalEpisodes] copies files in, so imports run one at a time. */
    private val localImport = Mutex()

    /**
     * Held by every Up Next write that reads a position and then inserts relative to it, so the
     * playback service auto-queueing and the user tapping "Add" can't both claim the same slot.
     */
    private val queueWrite = Mutex()

    fun observePodcasts(): Flow<List<Podcast>> = podcastDao.observeAll()
    fun observePodcast(id: Long): Flow<Podcast?> = podcastDao.observeById(id)
    fun observeEpisodes(podcastId: Long): Flow<List<Episode>> = episodeDao.observeForPodcast(podcastId)
    fun observeEpisode(id: Long): Flow<Episode?> = episodeDao.observeById(id)

    /** The newest unplayed episodes across all subscriptions; [limit] keeps huge back catalogues out. */
    fun observeUnplayed(limit: Int = 500): Flow<List<NewEpisode>> =
        episodeDao.observeUnplayed(limit).distinctUntilChanged()

    suspend fun getPodcast(id: Long): Podcast? = podcastDao.getById(id)
    suspend fun getEpisode(id: Long): Episode? = episodeDao.getById(id)

    suspend fun search(term: String): List<PodcastSearchResult> = itunes.search(term)

    /** Subscribe to a feed URL (idempotent). Returns the podcast id. */
    suspend fun subscribe(feedUrl: String): Long {
        val parsed = feedFetcher.fetch(feedUrl)
        val existing = podcastDao.getByFeedUrl(feedUrl)
        val podcastId: Long = if (existing == null) {
            val inserted = podcastDao.insert(
                Podcast(
                    feedUrl = feedUrl,
                    title = parsed.title ?: feedUrl,
                    author = parsed.author,
                    description = parsed.description,
                    artworkUrl = parsed.imageUrl,
                    lastRefreshed = System.currentTimeMillis(),
                ),
            )
            if (inserted == -1L) podcastDao.getByFeedUrl(feedUrl)!!.id else inserted
        } else {
            updatePodcastFromFeed(existing, parsed)
            existing.id
        }
        insertNewEpisodes(podcastId, parsed)
        return podcastId
    }

    /**
     * Re-fetch a subscribed feed and add any new episodes. Returns the ones that are news to the
     * user: not the back catalogue a first fetch brings in, nor old episodes reappearing because
     * the feed moved host and changed every guid.
     */
    suspend fun refresh(podcastId: Long): List<Episode> {
        val podcast = podcastDao.getById(podcastId) ?: return emptyList()
        // A user-created podcast has no feed behind it; its episodes only change when the user
        // adds or removes files.
        if (podcast.isLocal) return emptyList()
        // Never refreshed (just restored from a backup, or a refresh whose write failed): the HTTP
        // cache may still hold this feed from before, and a 304 would then leave the podcast with
        // only the episodes the backup carried. Parse it in full once.
        val parsed = feedFetcher.fetchIfChanged(podcast.feedUrl, alwaysParse = podcast.lastRefreshed == 0L)
        if (parsed == null) {
            // Unchanged since the last fetch: nothing new to write.
            podcastDao.setLastRefreshed(podcastId, System.currentTimeMillis())
            return emptyList()
        }
        val newestBefore = episodeDao.maxPubDate(podcastId)
        updatePodcastFromFeed(podcast, parsed)
        val inserted = insertNewEpisodes(podcastId, parsed)
        if (podcast.lastRefreshed == 0L || newestBefore == null) return emptyList()
        // An episode without a date can't be told apart from an old one; count it as new.
        return inserted.filter { it.pubDate > newestBefore || it.pubDate <= 0 }
    }

    /**
     * Refresh subscribed feeds not refreshed within [maxAgeMs] (default 30 min); broken feeds are
     * skipped. [onNewEpisodes] hears about each feed's new episodes as soon as they're in, so a pass
     * that's cut short has still reported everything it stored. Returns false when there were feeds
     * to fetch and not one of them could be (no working connection, most likely).
     */
    suspend fun refreshStalePodcasts(
        maxAgeMs: Long = 30 * 60 * 1000L,
        onNewEpisodes: suspend (podcastId: Long, episodes: List<Episode>) -> Unit = { _, _ -> },
    ): Boolean {
        // Called from every home-screen resume; a second resume while the first pass is still
        // working through the feeds would otherwise re-download each one it hasn't reached yet.
        if (!staleRefresh.tryLock()) return true
        var succeeded = 0
        var failed = 0
        try {
            val now = System.currentTimeMillis()
            for (podcast in podcastDao.getAll()) {
                if (podcast.isLocal) continue
                if (now - podcast.lastRefreshed < maxAgeMs) continue
                try {
                    val new = refresh(podcast.id)
                    succeeded++
                    if (new.isNotEmpty()) onNewEpisodes(podcast.id, new)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    failed++
                }
            }
        } finally {
            staleRefresh.unlock()
        }
        return failed == 0 || succeeded > 0
    }

    /** Unsubscribing throws away the episode rows, so their downloaded files go with them. */
    suspend fun unsubscribe(podcastId: Long) = withContext(Dispatchers.IO) {
        for (episode in episodeDao.getDownloadedForPodcast(podcastId)) {
            downloadStore.delete(episode.downloadPath)
        }
        podcastDao.deleteById(podcastId)
        // Harmless for a subscribed feed (it owns no local directory), so it needn't be guarded.
        localStore.deleteForPodcast(podcastId)
    }

    // ── User-created podcasts ──────────────────────────────────────────────

    /**
     * Creates or updates a podcast the user is building themselves. Pass a [podcastId] of 0 to
     * create one; [artworkUri] is a freshly picked image to copy in, or null to keep the current
     * cover.
     *
     * Returns the podcast id, which for a create is the newly assigned one.
     */
    suspend fun saveLocalPodcast(
        podcastId: Long,
        title: String,
        author: String?,
        description: String?,
        artworkUri: Uri?,
    ): Long {
        val id = if (podcastId == 0L) {
            podcastDao.insert(
                Podcast(
                    // Nothing ever fetches this; it exists so the unique feedUrl index has
                    // something distinct to hold for every user-created podcast.
                    feedUrl = "$LOCAL_FEED_PREFIX${UUID.randomUUID()}",
                    title = title,
                    lastRefreshed = System.currentTimeMillis(),
                    isLocal = true,
                ),
            )
        } else {
            podcastId
        }
        val existing = podcastDao.getById(id) ?: return id
        // Copy the new cover in before the old one goes, so a failed import leaves the current
        // artwork intact rather than none at all.
        val artwork = artworkUri?.let { localStore.importImage(id, it) }
            ?.also { localStore.deleteOwned(existing.artworkUrl) }
        podcastDao.update(
            existing.copy(
                title = title,
                author = author,
                description = description,
                artworkUrl = artwork ?: existing.artworkUrl,
            ),
        )
        return id
    }

    /**
     * Copies picked audio files into a user-created podcast, in the order they were picked, and
     * returns how many landed. Files that can't be read are skipped rather than failing the batch.
     */
    suspend fun addLocalEpisodes(podcastId: Long, uris: List<Uri>): Int = localImport.withLock {
        val podcast = podcastDao.getById(podcastId) ?: return@withLock 0
        if (!podcast.isLocal) return@withLock 0
        // Stamped after everything already in the podcast (and never in the past), one millisecond
        // apart, so the list keeps the order the user picked them in. Serialised by [localImport],
        // so two imports started back to back can't read the same starting date and interleave.
        var pubDate = maxOf(episodeDao.maxPubDate(podcastId) ?: 0L, System.currentTimeMillis())
        val importedAt = System.currentTimeMillis()
        var added = 0
        // Each episode is written as soon as its file is in, rather than all at the end: the user
        // sees the podcast fill up, and a process death part-way through costs at most the file
        // being copied, instead of leaving every copy so far orphaned with no rows pointing at them.
        for (uri in uris) {
            val imported = localStore.importAudio(podcastId, uri) ?: continue
            val episode = Episode(
                podcastId = podcastId,
                guid = "$LOCAL_GUID_PREFIX${UUID.randomUUID()}",
                title = imported.title,
                audioUrl = imported.fileUri,
                pubDate = ++pubDate,
                durationMs = imported.durationMs,
                imageUrl = imported.artworkUri,
                // A local episode's file is already the only copy that will ever exist for
                // it — there's no network fetch behind it — so it counts as "downloaded" from
                // the moment it's added, and shows up on the Downloads screen straight away.
                downloadPath = imported.filePath,
                downloadSizeBytes = imported.sizeBytes,
                downloadedAt = importedAt,
            )
            val inserted = try {
                episodeDao.insertAll(listOf(episode)).firstOrNull()?.let { it > 0 } == true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The podcast was deleted while its files were still copying in (the episode's
                // foreign key no longer resolves). Nothing more can land; drop this copy too.
                false
            }
            if (!inserted) {
                localStore.deleteOwned(imported.fileUri)
                localStore.deleteOwned(imported.artworkUri)
                if (podcastDao.getById(podcastId) == null) {
                    localStore.deleteForPodcast(podcastId)
                    break
                }
                continue
            }
            added++
        }
        added
    }

    /** Removes one episode of a user-created podcast, and the files that came with it. */
    suspend fun deleteLocalEpisode(episodeId: Long): Unit = withContext(Dispatchers.IO) {
        val episode = episodeDao.getById(episodeId) ?: return@withContext
        downloadStore.delete(episode.downloadPath)
        localStore.deleteOwned(episode.audioUrl)
        localStore.deleteOwned(episode.imageUrl)
        // The Up Next row goes with it (foreign key cascade).
        episodeDao.deleteById(episodeId)
    }

    // ── Downloads ──────────────────────────────────────────────────────────

    fun observeDownloads(): Flow<List<EpisodeWithPodcast>> = episodeDao.observeDownloaded()
    fun observeDownloadedEpisodeIds(): Flow<List<Long>> = episodeDao.observeDownloadedIds()

    /** Records a completed download; [hasVideo] is true when the saved file carries the video track. */
    suspend fun setDownloaded(episodeId: Long, path: String, sizeBytes: Long, hasVideo: Boolean) =
        episodeDao.setDownload(episodeId, path, sizeBytes, System.currentTimeMillis(), hasVideo)

    /**
     * Deletes an episode's downloaded audio; the episode itself (and its progress) stays — except
     * for a local episode, which has no other source to fall back on, so "deleting the download"
     * there means removing the episode outright (see [deleteLocalEpisode]).
     */
    suspend fun deleteDownload(episodeId: Long): Unit = withContext(Dispatchers.IO) {
        val episode = episodeDao.getById(episodeId) ?: return@withContext
        val podcast = podcastDao.getById(episode.podcastId)
        if (podcast?.isLocal == true) {
            deleteLocalEpisode(episodeId)
            return@withContext
        }
        downloadStore.delete(episode.downloadPath)
        episodeDao.setDownload(episodeId, null, 0, 0, false)
    }

    /** Only ever touches real downloads — a local episode's file is its only copy, not a cache. */
    suspend fun deleteAllDownloads() = withContext(Dispatchers.IO) {
        for (episode in episodeDao.getDownloadedFromFeeds()) {
            downloadStore.delete(episode.downloadPath)
            episodeDao.setDownload(episode.id, null, 0, 0, false)
        }
    }

    /**
     * Drops files in the download directory that no episode row points at any more (left behind by
     * an unsubscribe or a crash mid-download), and clears rows whose file has vanished.
     */
    suspend fun pruneDownloads(activePaths: () -> Collection<String> = ::emptyList) = withContext(Dispatchers.IO) {
        markLocalEpisodesDownloaded()
        val downloaded = episodeDao.getDownloaded()
        val known = downloaded.mapNotNull { it.downloadPath }
        // Asked for here, not passed in already-evaluated: the database read above suspends, and a
        // download started while it was in flight would be missing from a list snapshotted before
        // it — the sweep would delete the part file out from under the running transfer.
        downloadStore.deleteExcept(known + activePaths())
        for (episode in downloaded) {
            val path = episode.downloadPath ?: continue
            if (!File(path).exists()) episodeDao.setDownload(episode.id, null, 0, 0, false)
        }
    }

    /**
     * Local episodes added before they counted as "downloaded" have no download path yet, so they'd
     * be missing from the Downloads screen. Fill it in from the file their audio already points at.
     */
    private suspend fun markLocalEpisodesDownloaded() {
        for (episode in episodeDao.getLocalNotMarkedDownloaded()) {
            val uri = runCatching { Uri.parse(episode.audioUrl) }.getOrNull() ?: continue
            if (uri.scheme != "file") continue
            val file = uri.path?.let(::File)?.takeIf { it.exists() } ?: continue
            episodeDao.setDownload(episode.id, file.absolutePath, file.length(), file.lastModified(), false)
        }
    }

    // ── Up Next queue ──────────────────────────────────────────────────────

    fun observeQueue(): Flow<List<EpisodeWithPodcast>> = queueDao.observeQueue()
    fun observeQueueEpisodeIds(): Flow<List<Long>> = queueDao.observeEpisodeIds()

    /**
     * The queue with each episode's downloaded file, re-emitted only when that changes — not on
     * every write to the episodes table (the playing episode's position is saved every few seconds).
     */
    fun observeQueueSources(): Flow<List<QueuedSource>> =
        queueDao.observeQueueSources().distinctUntilChanged()

    /** Append an episode to the end of the queue (no-op if already queued). */
    suspend fun addToQueue(episodeId: Long) = queueWrite.withLock {
        val end = queueDao.maxPosition() ?: 0L
        queueDao.insert(QueueItem(episodeId, end + 1))
    }

    /** Move an episode to the front of the queue so it plays next. */
    suspend fun playNext(episodeId: Long) = queueWrite.withLock {
        val front = queueDao.minPosition() ?: 0L
        // Re-insert at the front; remove first so an already-queued episode moves rather than sticks.
        queueDao.remove(episodeId)
        queueDao.insert(QueueItem(episodeId, front - 1))
    }

    suspend fun removeFromQueue(episodeId: Long) = queueDao.remove(episodeId)

    /** Where [episodeId] sits in Up Next, or null when it isn't queued — captured to undo a change. */
    suspend fun queueSlot(episodeId: Long): QueueItem? =
        queueDao.getAll().firstOrNull { it.episodeId == episodeId }

    /**
     * Undo a queue change: put the episode back exactly where [slot] had it, or take it out again
     * when it wasn't queued before ([slot] null).
     */
    suspend fun restoreQueueSlot(episodeId: Long, slot: QueueItem?) = queueWrite.withLock {
        queueDao.remove(episodeId)
        if (slot != null) queueDao.insert(slot)
    }
    suspend fun clearQueue() = queueDao.clear()

    /**
     * The user just started [episodeId]: it's now the current episode, so drop it from the queue,
     * and — when [autoQueueNewer] is on — line up that podcast's newer unplayed episodes behind it.
     */
    suspend fun onEpisodeStarted(episodeId: Long, autoQueueNewer: Boolean) {
        queueDao.remove(episodeId)
        if (autoQueueNewer) autoEnqueueNewerEpisodes(episodeId)
    }

    /** The episode id at the head of the queue (next to autoplay), without removing it. */
    suspend fun peekNextId(): Long? = queueDao.firstEpisodeId()

    /**
     * Append the current episode's newer, still-unplayed siblings to the queue, oldest first — or,
     * for a podcast with [Podcast.reverseQueue] on, its older ones, newest first.
     */
    private suspend fun autoEnqueueNewerEpisodes(currentEpisodeId: Long) {
        val current = episodeDao.getById(currentEpisodeId) ?: return
        val reverse = podcastDao.getById(current.podcastId)?.reverseQueue == true
        val newer = if (reverse) {
            episodeDao.olderUnplayed(current.podcastId, current.pubDate, current.id)
        } else {
            episodeDao.newerUnplayed(current.podcastId, current.pubDate, current.id)
        }
        if (newer.isEmpty()) return
        queueWrite.withLock {
            val alreadyQueued = queueDao.getAll().mapTo(HashSet()) { it.episodeId }
            var position = queueDao.maxPosition() ?: 0L
            val toAdd = newer
                .filter { it.id != currentEpisodeId && it.id !in alreadyQueued }
                .map { QueueItem(it.id, ++position) }
            if (toAdd.isNotEmpty()) queueDao.insertAll(toAdd)
        }
    }

    /**
     * Makes sure the episode that follows [currentEpisodeId] — the next newer unplayed one, or for a
     * [Podcast.reverseQueue] podcast the next older one — is in Up Next, appending it when it isn't.
     * Run with auto-queue on whenever an episode starts playing (by [be.miro.onecast.playback.PlaybackService])
     * and when the app opens, so an episode that arrived (or was dropped from the queue) since the
     * current one was started still lines up behind it.
     */
    suspend fun ensureNextEpisodeQueued(currentEpisodeId: Long) {
        val current = episodeDao.getById(currentEpisodeId) ?: return
        val reverse = podcastDao.getById(current.podcastId)?.reverseQueue == true
        val next = if (reverse) {
            episodeDao.olderUnplayed(current.podcastId, current.pubDate, current.id)
        } else {
            episodeDao.newerUnplayed(current.podcastId, current.pubDate, current.id)
        }.firstOrNull() ?: return
        addToQueue(next.id) // IGNORE on conflict: already queued stays where it is
    }

    suspend fun setReverseQueue(podcastId: Long, reverse: Boolean) =
        podcastDao.setReverseQueue(podcastId, reverse)

    /** Saves a podcast's own playback settings; 0 for any of them means "off" / "use the app's". */
    suspend fun setPlaybackSettings(podcastId: Long, speed: Float, introSeconds: Int, outroSeconds: Int) =
        podcastDao.setPlaybackSettings(podcastId, speed, introSeconds.coerceAtLeast(0), outroSeconds.coerceAtLeast(0))

    suspend fun setNotifyNewEpisodes(podcastId: Long, notify: Boolean) =
        podcastDao.setNotifyNewEpisodes(podcastId, notify)

    // ── Media library (Android Auto, voice) ────────────────────────────────

    suspend fun getPodcastsByTitle(): List<Podcast> = podcastDao.getAllByTitle()
    suspend fun getQueue(): List<EpisodeWithPodcast> = queueDao.getQueue()
    suspend fun getDownloads(): List<EpisodeWithPodcast> = episodeDao.getDownloadedWithPodcast()

    /** Part of a podcast's episodes, in the order its screen lists them. */
    suspend fun getEpisodePage(podcast: Podcast, includePlayed: Boolean, limit: Int, offset: Int): List<Episode> =
        episodeDao.pageForPodcast(podcast.id, includePlayed, oldestFirst = podcast.isLocal, limit, offset)

    suspend fun searchPodcasts(query: String): List<Podcast> = podcastDao.search(likePattern(query))
    suspend fun searchEpisodes(query: String, limit: Int): List<EpisodeWithPodcast> =
        episodeDao.search(likePattern(query), limit)

    suspend fun firstEpisodeToPlay(podcast: Podcast): Episode? =
        episodeDao.firstToPlay(podcast.id, oldestFirst = podcast.isLocal)

    // For the launcher (launcher/LauncherProvider).
    suspend fun findEpisodes(query: String, limit: Int): List<EpisodeHit> = episodeDao.find(likePattern(query), limit)
    suspend fun getEpisodeHit(id: Long): EpisodeHit? = episodeDao.getHit(id)

    /** A LIKE pattern matching [query] anywhere, with its own wildcards taken literally. */
    private fun likePattern(query: String): String =
        "%" + query.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"

    // ── Bookmarks ──────────────────────────────────────────────────────────

    fun observeBookmarks(episodeId: Long): Flow<List<Bookmark>> =
        bookmarkDao.observeForEpisode(episodeId).distinctUntilChanged()

    suspend fun addBookmark(episodeId: Long, positionMs: Long, note: String) {
        bookmarkDao.insert(
            Bookmark(
                episodeId = episodeId,
                positionMs = positionMs,
                note = note,
                createdAt = System.currentTimeMillis(),
            ),
        )
    }

    suspend fun setBookmarkNote(id: Long, note: String) = bookmarkDao.setNote(id, note)
    suspend fun deleteBookmark(id: Long) = bookmarkDao.delete(id)

    /** Undo a delete: the bookmark comes back exactly as it was, unless its episode is gone by now. */
    suspend fun restoreBookmark(bookmark: Bookmark) {
        if (episodeDao.getById(bookmark.episodeId) != null) bookmarkDao.insert(bookmark)
    }

    // ── Listening stats ────────────────────────────────────────────────────

    fun observeListeningDays(): Flow<List<DayTotal>> = listeningDao.observeDays().distinctUntilChanged()
    fun observeTopPodcasts(limit: Int): Flow<List<PodcastTotal>> =
        listeningDao.observeTopPodcasts(limit).distinctUntilChanged()

    /** Adds a stretch of listening to [episodeId]'s podcast on [day]. */
    suspend fun recordListening(
        episodeId: Long,
        day: Long,
        listenedMs: Long,
        speedSavedMs: Long,
        silenceSavedMs: Long,
    ) {
        val podcast = episodeDao.getById(episodeId)?.let { podcastDao.getById(it.podcastId) } ?: return
        listeningDao.add(
            ListeningDay(
                day, podcast.feedUrl, podcast.title, podcast.artworkUrl,
                listenedMs, speedSavedMs, silenceSavedMs,
            ),
        )
    }

    suspend fun setPlayed(episodeId: Long, played: Boolean) = episodeDao.setPlayed(episodeId, played)

    /**
     * Undo a played/unplayed change: restore the flag and the resume position captured before it
     * (marking played clears the position).
     */
    suspend fun restorePlayedState(episodeId: Long, played: Boolean, positionMs: Long) {
        episodeDao.setPlayed(episodeId, played)
        episodeDao.updatePosition(episodeId, positionMs)
    }
    suspend fun setAllPlayed(podcastId: Long, played: Boolean) = episodeDao.setAllPlayed(podcastId, played)

    /** [heardAt] is left as it was when null (see [Episode.lastHeardAt]). */
    suspend fun savePosition(episodeId: Long, positionMs: Long, heardAt: Long?) =
        if (heardAt == null) episodeDao.updatePosition(episodeId, positionMs)
        else episodeDao.updatePosition(episodeId, positionMs, heardAt)

    suspend fun saveDurationIfUnknown(episodeId: Long, durationMs: Long) =
        episodeDao.updateDurationIfUnknown(episodeId, durationMs)

    /**
     * Returns the episode's chapters, lazily fetching and caching a Podcasting 2.0
     * JSON chapters file on first request when no inline chapters were in the feed.
     */
    suspend fun ensureChapters(episodeId: Long): List<Chapter> {
        val episode = episodeDao.getById(episodeId) ?: return emptyList()
        if (episode.chapters.isNotEmpty()) return episode.chapters
        val url = episode.chaptersUrl ?: return emptyList()
        return try {
            chaptersClient.fetch(url).also {
                if (it.isNotEmpty()) episodeDao.updateChapters(episodeId, it)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Parsed transcripts by URL: re-opening the transcript (or the player) shouldn't refetch it. */
    private val transcripts = LruCache<String, Transcript>(TRANSCRIPT_CACHE_SIZE)

    /**
     * The episode's transcript, fetched and parsed on first request; null when it has none or it
     * couldn't be loaded (the caller says so). Kept in memory only — they're cheap to fetch again.
     */
    suspend fun loadTranscript(episodeId: Long): Transcript? {
        val episode = episodeDao.getById(episodeId) ?: return null
        val url = episode.transcriptUrl ?: return null
        transcripts.get(url)?.let { return it }
        return withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder().url(url).header("User-Agent", "OnecastApp/1.0 (Android)").build()
                val body = httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@withContext null
                    response.body?.string()
                } ?: return@withContext null
                TranscriptParser.parse(body, episode.transcriptType, url)
                    .takeIf { it.lines.isNotEmpty() }
                    ?.also { transcripts.put(url, it) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    /**
     * Writes only the feed-owned columns: [existing] was read before a network fetch, and writing the
     * whole row back would undo anything the user changed meanwhile (e.g. reverse Up Next).
     */
    private suspend fun updatePodcastFromFeed(existing: Podcast, parsed: ParsedFeed) {
        podcastDao.updateFromFeed(
            id = existing.id,
            title = parsed.title ?: existing.title,
            author = parsed.author ?: existing.author,
            description = parsed.description ?: existing.description,
            artworkUrl = parsed.imageUrl ?: existing.artworkUrl,
            lastRefreshed = System.currentTimeMillis(),
        )
    }

    private suspend fun insertNewEpisodes(podcastId: Long, parsed: ParsedFeed): List<Episode> {
        val episodes = parsed.episodes.map { e ->
            Episode(
                podcastId = podcastId,
                guid = e.guid,
                title = e.title,
                description = e.description,
                // A video-only item has no audio enclosure to fall back on: play the video file
                // (its audio track) rather than dropping the episode.
                audioUrl = e.audioUrl ?: e.videoUrl.orEmpty(),
                videoUrl = e.videoUrl,
                pubDate = e.pubDate,
                durationMs = e.durationMs,
                imageUrl = e.imageUrl,
                chapters = e.chapters,
                chaptersUrl = e.chaptersUrl,
                transcriptUrl = e.transcriptUrl,
                transcriptType = e.transcriptType,
            )
        }
        // IGNORE conflicts on (podcastId, guid) → only genuinely new episodes are added; ones that
        // already existed (e.g. from before chapter/image support) get that info backfilled.
        return episodeDao.insertAndBackfill(podcastId, episodes)
    }

    private companion object {
        const val LOCAL_FEED_PREFIX = "onecast:local/"
        const val LOCAL_GUID_PREFIX = "onecast:local-episode/"
        const val TRANSCRIPT_CACHE_SIZE = 4
    }
}
