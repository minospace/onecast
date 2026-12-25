package be.miro.onecast.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface EpisodeDao {

    /**
     * Newest first. Episodes that share a publication date (an audiobook whose chapters were all
     * published at once, or a feed without parseable dates) fall back to the order they were added,
     * the same total order [newerUnplayed]/[olderUnplayed] walk, so "next" matches the list.
     */
    @Query("SELECT * FROM episodes WHERE podcastId = :podcastId ORDER BY pubDate DESC, id DESC")
    fun observeForPodcast(podcastId: Long): Flow<List<Episode>>

    @Query("SELECT * FROM episodes WHERE id = :id")
    fun observeById(id: Long): Flow<Episode?>

    @Query("SELECT * FROM episodes WHERE id = :id")
    suspend fun getById(id: Long): Episode?

    /**
     * Unplayed episodes of a podcast that come after the one at ([pubDate], [id]), oldest first —
     * the newer episodes to line up behind the one the user just started. Ties on the date are
     * broken by id (the order the feed listed them in): audiobook feeds often publish every chapter
     * with the same timestamp, and a strict date comparison would then find nothing to queue.
     */
    @Query(
        "SELECT * FROM episodes WHERE podcastId = :podcastId AND isPlayed = 0 " +
            "AND (pubDate > :pubDate OR (pubDate = :pubDate AND id > :id)) " +
            "ORDER BY pubDate ASC, id ASC",
    )
    suspend fun newerUnplayed(podcastId: Long, pubDate: Long, id: Long): List<Episode>

    /**
     * Unplayed episodes of a podcast that come before the one at ([pubDate], [id]), newest first —
     * what a podcast with "reverse Up Next" lines up behind the one the user just started.
     */
    @Query(
        "SELECT * FROM episodes WHERE podcastId = :podcastId AND isPlayed = 0 " +
            "AND (pubDate < :pubDate OR (pubDate = :pubDate AND id < :id)) " +
            "ORDER BY pubDate DESC, id DESC",
    )
    suspend fun olderUnplayed(podcastId: Long, pubDate: Long, id: Long): List<Episode>

    /**
     * The newest publication date in a podcast, or null when it has no episodes. Used to stamp
     * freshly imported local files so they land after everything already there, in pick order.
     */
    @Query("SELECT MAX(pubDate) FROM episodes WHERE podcastId = :podcastId")
    suspend fun maxPubDate(podcastId: Long): Long?

    /** Only new items are written; existing (podcastId, guid) rows are kept as-is. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(episodes: List<Episode>): List<Long>

    /**
     * Drops a single episode. Only ever used on a local podcast's episodes — a feed episode would
     * come straight back on the next refresh. The queue row goes with it (foreign key cascade).
     */
    @Query("DELETE FROM episodes WHERE id = :id")
    suspend fun deleteById(id: Long)

    /** Marking played also clears the resume position so it won't auto-resume. */
    @Query(
        "UPDATE episodes SET isPlayed = :played, " +
            "positionMs = CASE WHEN :played THEN 0 ELSE positionMs END WHERE id = :id",
    )
    suspend fun setPlayed(id: Long, played: Boolean)

    /** Bulk mark every episode of a podcast played/unplayed; clears resume positions when played. */
    @Query(
        "UPDATE episodes SET isPlayed = :played, " +
            "positionMs = CASE WHEN :played THEN 0 ELSE positionMs END WHERE podcastId = :podcastId",
    )
    suspend fun setAllPlayed(podcastId: Long, played: Boolean)

    @Query("UPDATE episodes SET positionMs = :positionMs WHERE id = :id")
    suspend fun updatePosition(id: Long, positionMs: Long)

    /** As [updatePosition], also recording when the episode was heard there (see [Episode.lastHeardAt]). */
    @Query("UPDATE episodes SET positionMs = :positionMs, lastHeardAt = :heardAt WHERE id = :id")
    suspend fun updatePosition(id: Long, positionMs: Long, heardAt: Long)

    @Query("UPDATE episodes SET durationMs = :durationMs WHERE id = :id AND durationMs <= 0")
    suspend fun updateDurationIfUnknown(id: Long, durationMs: Long)

    /** Caches chapters fetched from a Podcasting 2.0 JSON file on first play. */
    @Query("UPDATE episodes SET chapters = :chapters WHERE id = :id")
    suspend fun updateChapters(id: Long, chapters: List<Chapter>)

    /**
     * Backfills chapter info parsed from the feed onto an episode row that already existed
     * (e.g. from before chapter support was added), without touching any chapters already
     * fetched and cached from a Podcasting 2.0 JSON chapters file.
     */
    @Query(
        "UPDATE episodes SET chapters = :chapters, chaptersUrl = :chaptersUrl " +
            "WHERE podcastId = :podcastId AND guid = :guid AND chapters = '[]' AND chaptersUrl IS NULL",
    )
    suspend fun backfillChapters(podcastId: Long, guid: String, chapters: List<Chapter>, chaptersUrl: String?)

    /** Backfills per-episode artwork onto a row that already existed before image support. */
    @Query("UPDATE episodes SET imageUrl = :imageUrl WHERE podcastId = :podcastId AND guid = :guid AND imageUrl IS NULL")
    suspend fun backfillImage(podcastId: Long, guid: String, imageUrl: String?)

    /** Backfills the video URL onto a row that already existed before video support. */
    @Query("UPDATE episodes SET videoUrl = :videoUrl WHERE podcastId = :podcastId AND guid = :guid AND videoUrl IS NULL")
    suspend fun backfillVideo(podcastId: Long, guid: String, videoUrl: String?)

    /**
     * Keeps the transcript link current: backfilled onto rows from before transcript support, and
     * followed when the feed moves or re-types it (transcripts are often added after publishing).
     */
    @Query(
        "UPDATE episodes SET transcriptUrl = :url, transcriptType = :type " +
            "WHERE podcastId = :podcastId AND guid = :guid " +
            "AND (transcriptUrl IS NULL OR transcriptUrl != :url OR transcriptType IS NOT :type)",
    )
    suspend fun updateTranscript(podcastId: Long, guid: String, url: String, type: String?)

    /**
     * Follows a feed that moved its enclosures (a host migration keeps the guids but changes every
     * URL; signed CDN links expire), so older episodes don't stay pinned to dead links.
     */
    @Query(
        "UPDATE episodes SET audioUrl = :audioUrl WHERE podcastId = :podcastId AND guid = :guid " +
            "AND audioUrl != :audioUrl",
    )
    suspend fun refreshAudioUrl(podcastId: Long, guid: String, audioUrl: String)

    @Query(
        "UPDATE episodes SET videoUrl = :videoUrl WHERE podcastId = :podcastId AND guid = :guid " +
            "AND videoUrl IS NOT NULL AND videoUrl != :videoUrl",
    )
    suspend fun refreshVideoUrl(podcastId: Long, guid: String, videoUrl: String)

    /**
     * Writes a freshly parsed feed: inserts the new episodes, then backfills chapter/image/video
     * info onto the ones that already existed. One transaction rather than one per statement — a
     * feed with hundreds of items otherwise costs hundreds of separate commits (each a disk sync)
     * on every refresh, and wakes every observer of the table between them.
     *
     * Returns the episodes that weren't there before, with their new ids.
     */
    @Transaction
    suspend fun insertAndBackfill(podcastId: Long, episodes: List<Episode>): List<Episode> {
        val ids = insertAll(episodes)
        for (e in episodes) {
            if (e.chapters.isNotEmpty() || e.chaptersUrl != null) {
                backfillChapters(podcastId, e.guid, e.chapters, e.chaptersUrl)
            }
            if (e.imageUrl != null) backfillImage(podcastId, e.guid, e.imageUrl)
            if (e.videoUrl != null) {
                backfillVideo(podcastId, e.guid, e.videoUrl)
                refreshVideoUrl(podcastId, e.guid, e.videoUrl)
            }
            if (e.audioUrl.isNotBlank()) refreshAudioUrl(podcastId, e.guid, e.audioUrl)
            if (e.transcriptUrl != null) updateTranscript(podcastId, e.guid, e.transcriptUrl, e.transcriptType)
        }
        return episodes.zip(ids).filter { (_, id) -> id > 0 }.map { (e, id) -> e.copy(id = id) }
    }

    // ── New episodes ───────────────────────────────────────────────────────

    /**
     * Unplayed episodes of every subscribed feed, newest first. A podcast the user built is left
     * out: nothing new ever comes out for it, and its dates only say when the files were added.
     */
    @Query(
        "SELECT e.id, e.podcastId, e.title, e.imageUrl, e.pubDate, e.durationMs, e.positionMs, " +
            "p.title AS podcastTitle, p.artworkUrl AS podcastArtwork " +
            "FROM episodes e INNER JOIN podcasts p ON e.podcastId = p.id " +
            "WHERE e.isPlayed = 0 AND p.isLocal = 0 " +
            "ORDER BY e.pubDate DESC, e.id DESC LIMIT :limit",
    )
    fun observeUnplayed(limit: Int): Flow<List<NewEpisode>>

    // ── Media library (Android Auto, voice) ────────────────────────────────

    /**
     * One page of a podcast's episodes in list order, for browsing outside the app: newest first,
     * or [oldestFirst] as a user-created podcast is listed.
     */
    @Query(
        "SELECT * FROM episodes WHERE podcastId = :podcastId AND (:includePlayed OR isPlayed = 0) " +
            "ORDER BY CASE WHEN :oldestFirst THEN pubDate ELSE -pubDate END, " +
            "CASE WHEN :oldestFirst THEN id ELSE -id END LIMIT :limit OFFSET :offset",
    )
    suspend fun pageForPodcast(
        podcastId: Long, includePlayed: Boolean, oldestFirst: Boolean, limit: Int, offset: Int,
    ): List<Episode>

    /** Episodes whose title contains [pattern] (escaped with `\\`), unplayed first, then newest. */
    @Query(
        "SELECT e.*, p.title AS podcastTitle, p.artworkUrl AS podcastArtwork, p.isLocal AS podcastIsLocal " +
            "FROM episodes e INNER JOIN podcasts p ON e.podcastId = p.id " +
            "WHERE e.title LIKE :pattern ESCAPE '\\' " +
            "ORDER BY e.isPlayed ASC, e.pubDate DESC, e.id DESC LIMIT :limit",
    )
    suspend fun search(pattern: String, limit: Int): List<EpisodeWithPodcast>

    /**
     * For the launcher's search ([be.miro.onecast.launcher.LauncherProvider]): episodes named like
     * [pattern], and what's still to be heard of podcasts named like it. Those left halfway and in Up
     * Next come first, then the newest.
     */
    @Query(
        "SELECT e.id, e.title, p.title AS podcastTitle, e.durationMs, e.positionMs, e.isPlayed, e.pubDate, " +
            "EXISTS(SELECT 1 FROM queue q WHERE q.episodeId = e.id) AS isQueued " +
            "FROM episodes e INNER JOIN podcasts p ON e.podcastId = p.id " +
            "WHERE e.title LIKE :pattern ESCAPE '\\' OR (e.isPlayed = 0 AND p.title LIKE :pattern ESCAPE '\\') " +
            "ORDER BY e.isPlayed ASC, e.positionMs > 0 DESC, isQueued DESC, e.pubDate DESC, e.id DESC LIMIT :limit",
    )
    suspend fun find(pattern: String, limit: Int): List<EpisodeHit>

    @Query(
        "SELECT e.id, e.title, p.title AS podcastTitle, e.durationMs, e.positionMs, e.isPlayed, e.pubDate, " +
            "EXISTS(SELECT 1 FROM queue q WHERE q.episodeId = e.id) AS isQueued " +
            "FROM episodes e INNER JOIN podcasts p ON e.podcastId = p.id WHERE e.id = :id",
    )
    suspend fun getHit(id: Long): EpisodeHit?

    /** The episode a podcast should start with when asked for by name: part-way through, else the top of its list. */
    @Query(
        "SELECT * FROM episodes WHERE podcastId = :podcastId " +
            "ORDER BY isPlayed ASC, positionMs > 0 DESC, " +
            "CASE WHEN :oldestFirst THEN pubDate ELSE -pubDate END, " +
            "CASE WHEN :oldestFirst THEN id ELSE -id END LIMIT 1",
    )
    suspend fun firstToPlay(podcastId: Long, oldestFirst: Boolean): Episode?

    // ── Backup ─────────────────────────────────────────────────────────────

    /**
     * Every feed episode carrying state worth backing up: played, part-way through, in Up Next or bookmarked.
     * Untouched episodes are left out — the feed brings them back on the next refresh.
     */
    @Query(
        "SELECT e.* FROM episodes e INNER JOIN podcasts p ON e.podcastId = p.id " +
            "WHERE p.isLocal = 0 AND (e.isPlayed = 1 OR e.positionMs > 0 " +
            "OR e.id IN (SELECT episodeId FROM queue) OR e.id IN (SELECT episodeId FROM bookmarks))",
    )
    suspend fun getWithStateForBackup(): List<Episode>

    @Query("SELECT id FROM episodes WHERE podcastId = :podcastId AND guid = :guid")
    suspend fun idForGuid(podcastId: Long, guid: String): Long?

    @Query("UPDATE episodes SET isPlayed = :played, positionMs = :positionMs WHERE id = :id")
    suspend fun setPlayState(id: Long, played: Boolean, positionMs: Long)

    // ── Downloads ──────────────────────────────────────────────────────────

    /** Downloaded episodes, newest download first, each carrying its podcast title + artwork. */
    @Query(
        "SELECT e.*, p.title AS podcastTitle, p.artworkUrl AS podcastArtwork, p.isLocal AS podcastIsLocal " +
            "FROM episodes e " +
            "INNER JOIN podcasts p ON e.podcastId = p.id " +
            "WHERE e.downloadPath IS NOT NULL " +
            "ORDER BY e.downloadedAt DESC",
    )
    fun observeDownloaded(): Flow<List<EpisodeWithPodcast>>

    /** [observeDownloaded], read once. */
    @Query(
        "SELECT e.*, p.title AS podcastTitle, p.artworkUrl AS podcastArtwork, p.isLocal AS podcastIsLocal " +
            "FROM episodes e INNER JOIN podcasts p ON e.podcastId = p.id " +
            "WHERE e.downloadPath IS NOT NULL ORDER BY e.downloadedAt DESC",
    )
    suspend fun getDownloadedWithPodcast(): List<EpisodeWithPodcast>

    /** Ids of the episodes that have a downloaded file (cheap badge check for episode lists). */
    @Query("SELECT id FROM episodes WHERE downloadPath IS NOT NULL")
    fun observeDownloadedIds(): Flow<List<Long>>

    @Query("SELECT * FROM episodes WHERE downloadPath IS NOT NULL")
    suspend fun getDownloaded(): List<Episode>

    /**
     * Downloaded episodes of a real feed — excludes local podcasts' own files, which are always
     * "downloaded" (they have no other source) rather than an offline copy of something that can
     * be re-fetched. Used to bulk-delete only what bulk deletion actually means for.
     */
    @Query(
        "SELECT e.* FROM episodes e INNER JOIN podcasts p ON e.podcastId = p.id " +
            "WHERE e.downloadPath IS NOT NULL AND p.isLocal = 0",
    )
    suspend fun getDownloadedFromFeeds(): List<Episode>

    /** Local podcasts' episodes not yet marked "downloaded" — added before local files counted as one. */
    @Query(
        "SELECT e.* FROM episodes e INNER JOIN podcasts p ON e.podcastId = p.id " +
            "WHERE e.downloadPath IS NULL AND p.isLocal = 1",
    )
    suspend fun getLocalNotMarkedDownloaded(): List<Episode>

    @Query("SELECT * FROM episodes WHERE podcastId = :podcastId AND downloadPath IS NOT NULL")
    suspend fun getDownloadedForPodcast(podcastId: Long): List<Episode>

    /** Records a finished download; passing nulls/zeroes clears it again. */
    @Query(
        "UPDATE episodes SET downloadPath = :path, downloadSizeBytes = :sizeBytes, " +
            "downloadedAt = :downloadedAt, downloadHasVideo = :hasVideo WHERE id = :id",
    )
    suspend fun setDownload(id: Long, path: String?, sizeBytes: Long, downloadedAt: Long, hasVideo: Boolean)
}
