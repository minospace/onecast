package be.miro.onecast.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface PodcastDao {

    @Query("SELECT * FROM podcasts ORDER BY title COLLATE NOCASE ASC")
    fun observeAll(): Flow<List<Podcast>>

    @Query("SELECT * FROM podcasts")
    suspend fun getAll(): List<Podcast>

    @Query("SELECT * FROM podcasts WHERE id = :id")
    fun observeById(id: Long): Flow<Podcast?>

    @Query("SELECT * FROM podcasts WHERE id = :id")
    suspend fun getById(id: Long): Podcast?

    @Query("SELECT * FROM podcasts WHERE feedUrl = :feedUrl")
    suspend fun getByFeedUrl(feedUrl: String): Podcast?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(podcast: Podcast): Long

    @Update
    suspend fun update(podcast: Podcast)

    /** A feed refresh: the feed's own fields only, so user settings on the row are left alone. */
    @Query(
        "UPDATE podcasts SET title = :title, author = :author, description = :description, " +
            "artworkUrl = :artworkUrl, lastRefreshed = :lastRefreshed WHERE id = :id",
    )
    suspend fun updateFromFeed(
        id: Long,
        title: String,
        author: String?,
        description: String?,
        artworkUrl: String?,
        lastRefreshed: Long,
    )

    /** Stamps a refresh that found the feed unchanged, so it isn't re-checked until it's stale again. */
    @Query("UPDATE podcasts SET lastRefreshed = :time WHERE id = :id")
    suspend fun setLastRefreshed(id: Long, time: Long)

    @Query("UPDATE podcasts SET reverseQueue = :reverse WHERE id = :id")
    suspend fun setReverseQueue(id: Long, reverse: Boolean)

    /** The per-podcast playback settings (see [Podcast.playbackSpeed] and the skip fields). */
    @Query(
        "UPDATE podcasts SET playbackSpeed = :speed, skipIntroSeconds = :introSeconds, " +
            "skipOutroSeconds = :outroSeconds WHERE id = :id",
    )
    suspend fun setPlaybackSettings(id: Long, speed: Float, introSeconds: Int, outroSeconds: Int)

    @Query("UPDATE podcasts SET notifyNewEpisodes = :notify WHERE id = :id")
    suspend fun setNotifyNewEpisodes(id: Long, notify: Boolean)

    /** Podcasts whose title or author contains [pattern], a LIKE pattern escaped with `\\`. */
    @Query(
        "SELECT * FROM podcasts WHERE title LIKE :pattern ESCAPE '\\' OR author LIKE :pattern ESCAPE '\\' " +
            "ORDER BY title COLLATE NOCASE ASC",
    )
    suspend fun search(pattern: String): List<Podcast>

    @Query("SELECT * FROM podcasts ORDER BY title COLLATE NOCASE ASC")
    suspend fun getAllByTitle(): List<Podcast>

    @Query("DELETE FROM podcasts WHERE id = :id")
    suspend fun deleteById(id: Long)
}
