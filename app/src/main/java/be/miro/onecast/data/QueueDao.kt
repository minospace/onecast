package be.miro.onecast.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/** A queued episode and its downloaded file, if any (see [QueueDao.observeQueueSources]). */
data class QueuedSource(val episodeId: Long, val downloadPath: String?)

@Dao
interface QueueDao {

    /** The queue in play order, each row carrying its podcast title + artwork for the Up Next UI. */
    @Query(
        "SELECT e.*, p.title AS podcastTitle, p.artworkUrl AS podcastArtwork, p.isLocal AS podcastIsLocal " +
            "FROM episodes e " +
            "INNER JOIN queue q ON e.id = q.episodeId " +
            "INNER JOIN podcasts p ON e.podcastId = p.id " +
            "ORDER BY q.position ASC",
    )
    fun observeQueue(): Flow<List<EpisodeWithPodcast>>

    /** [observeQueue], read once. */
    @Query(
        "SELECT e.*, p.title AS podcastTitle, p.artworkUrl AS podcastArtwork, p.isLocal AS podcastIsLocal " +
            "FROM episodes e INNER JOIN queue q ON e.id = q.episodeId " +
            "INNER JOIN podcasts p ON e.podcastId = p.id ORDER BY q.position ASC",
    )
    suspend fun getQueue(): List<EpisodeWithPodcast>

    /**
     * The queue in play order, each episode with where its downloaded file is — what the playback
     * service needs to keep the next episode lined up from the right source (stream or file).
     */
    @Query(
        "SELECT q.episodeId AS episodeId, e.downloadPath AS downloadPath " +
            "FROM queue q INNER JOIN episodes e ON e.id = q.episodeId " +
            "ORDER BY q.position ASC",
    )
    fun observeQueueSources(): Flow<List<QueuedSource>>

    /** Just the queued episode ids (cheap membership check for episode lists). */
    @Query("SELECT episodeId FROM queue ORDER BY position ASC")
    fun observeEpisodeIds(): Flow<List<Long>>

    @Query("SELECT * FROM queue ORDER BY position ASC")
    suspend fun getAll(): List<QueueItem>

    /** The next episode to autoplay (head of the queue), or null when empty. */
    @Query("SELECT episodeId FROM queue ORDER BY position ASC LIMIT 1")
    suspend fun firstEpisodeId(): Long?

    @Query("SELECT MAX(position) FROM queue")
    suspend fun maxPosition(): Long?

    @Query("SELECT MIN(position) FROM queue")
    suspend fun minPosition(): Long?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(item: QueueItem)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(items: List<QueueItem>)

    @Query("DELETE FROM queue WHERE episodeId = :episodeId")
    suspend fun remove(episodeId: Long)

    @Query("DELETE FROM queue")
    suspend fun clear()
}
