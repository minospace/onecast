package be.miro.onecast.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface BookmarkDao {

    /** An episode's bookmarks in the order they come up while listening. */
    @Query("SELECT * FROM bookmarks WHERE episodeId = :episodeId ORDER BY positionMs ASC, id ASC")
    fun observeForEpisode(episodeId: Long): Flow<List<Bookmark>>

    @Query("SELECT * FROM bookmarks ORDER BY id ASC")
    suspend fun getAll(): List<Bookmark>

    @Query("SELECT * FROM bookmarks WHERE episodeId = :episodeId")
    suspend fun getForEpisode(episodeId: Long): List<Bookmark>

    /** Also puts a deleted bookmark back (undo): it still carries its id. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(bookmark: Bookmark): Long

    @Query("UPDATE bookmarks SET note = :note WHERE id = :id")
    suspend fun setNote(id: Long, note: String)

    @Query("DELETE FROM bookmarks WHERE id = :id")
    suspend fun delete(id: Long)
}
