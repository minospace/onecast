package be.miro.onecast.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

/** One day's listening across every podcast. */
data class DayTotal(val day: Long, val listenedMs: Long, val speedSavedMs: Long, val silenceSavedMs: Long)

/** One podcast's listening across every day. */
data class PodcastTotal(val feedUrl: String, val title: String, val artworkUrl: String?, val listenedMs: Long)

@Dao
interface ListeningDao {

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(row: ListeningDay): Long

    @Query(
        "UPDATE listening_days SET title = :title, artworkUrl = :artworkUrl, " +
            "listenedMs = listenedMs + :listenedMs, speedSavedMs = speedSavedMs + :speedSavedMs, " +
            "silenceSavedMs = silenceSavedMs + :silenceSavedMs WHERE day = :day AND feedUrl = :feedUrl",
    )
    suspend fun addTo(
        day: Long, feedUrl: String, title: String, artworkUrl: String?,
        listenedMs: Long, speedSavedMs: Long, silenceSavedMs: Long,
    )

    /** Adds [row]'s times to that podcast's day. (SQLite has no upsert before Android 11.) */
    @Transaction
    suspend fun add(row: ListeningDay) {
        if (insert(row) != -1L) return
        addTo(
            row.day, row.feedUrl, row.title, row.artworkUrl,
            row.listenedMs, row.speedSavedMs, row.silenceSavedMs,
        )
    }

    /** Raises a day to at least [row]'s times: restoring the same backup twice changes nothing. */
    @Transaction
    suspend fun merge(row: ListeningDay) {
        if (insert(row) == -1L) {
            raiseTo(row.day, row.feedUrl, row.listenedMs, row.speedSavedMs, row.silenceSavedMs)
        }
    }

    @Query(
        "UPDATE listening_days SET listenedMs = MAX(listenedMs, :listenedMs), " +
            "speedSavedMs = MAX(speedSavedMs, :speedSavedMs), " +
            "silenceSavedMs = MAX(silenceSavedMs, :silenceSavedMs) WHERE day = :day AND feedUrl = :feedUrl",
    )
    suspend fun raiseTo(day: Long, feedUrl: String, listenedMs: Long, speedSavedMs: Long, silenceSavedMs: Long)

    @Query(
        "SELECT day, SUM(listenedMs) AS listenedMs, SUM(speedSavedMs) AS speedSavedMs, " +
            "SUM(silenceSavedMs) AS silenceSavedMs FROM listening_days GROUP BY day ORDER BY day ASC",
    )
    fun observeDays(): Flow<List<DayTotal>>

    /** The most listened-to podcasts, by their current name and cover while they're subscribed. */
    @Query(
        "SELECT l.feedUrl AS feedUrl, COALESCE(p.title, l.title) AS title, " +
            "COALESCE(p.artworkUrl, l.artworkUrl) AS artworkUrl, SUM(l.listenedMs) AS listenedMs " +
            "FROM listening_days l LEFT JOIN podcasts p ON p.feedUrl = l.feedUrl " +
            "GROUP BY l.feedUrl ORDER BY SUM(l.listenedMs) DESC LIMIT :limit",
    )
    fun observeTopPodcasts(limit: Int): Flow<List<PodcastTotal>>

    @Query("SELECT * FROM listening_days ORDER BY day ASC")
    suspend fun getAll(): List<ListeningDay>
}
