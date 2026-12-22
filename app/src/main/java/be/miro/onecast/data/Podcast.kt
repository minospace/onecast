package be.miro.onecast.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * A podcast in the library. Usually a subscribed RSS feed; when [isLocal] is set it's one the user
 * created themselves and filled with their own audio files (see `local/LocalMediaStore`).
 */
@Entity(
    tableName = "podcasts",
    indices = [Index(value = ["feedUrl"], unique = true)],
)
data class Podcast(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val feedUrl: String,
    val title: String,
    val author: String? = null,
    val description: String? = null,
    val artworkUrl: String? = null,
    val lastRefreshed: Long = 0,
    /**
     * True for a podcast the user created in the app rather than subscribed to. It has no feed to
     * fetch — [feedUrl] is only a synthetic `onecast:local/<uuid>` value keeping the unique index
     * happy — so it is never refreshed, and its episodes point at files copied into app storage.
     */
    val isLocal: Boolean = false,
    /**
     * Reverses which way "auto-queue" walks this podcast: when set, starting an episode lines up
     * the *older* unplayed episodes (newest of those first) instead of the newer ones. Meant for
     * things like audiobooks whose chapters end up dated in reverse reading order.
     */
    val reverseQueue: Boolean = false,
    /**
     * Playback speed for this podcast's episodes, applied when one starts; 0 means "no preference"
     * — the app-wide speed the user last picked (see `AppSettings.playbackSpeed`) applies instead.
     */
    val playbackSpeed: Float = 0f,
    /** Seconds skipped at the start of every episode (a recurring intro); 0 skips nothing. */
    val skipIntroSeconds: Int = 0,
    /** Seconds cut from the end of every episode (a recurring outro or ad); 0 cuts nothing. */
    val skipOutroSeconds: Int = 0,
    /** Notify when the background refresh finds a new episode (see `refresh/FeedRefreshWorker`). */
    val notifyNewEpisodes: Boolean = false,
)
