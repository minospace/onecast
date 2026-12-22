package be.miro.onecast.data

import androidx.room.Entity

/**
 * What was listened to of one podcast on one day — the raw material of the Listening stats screen.
 *
 * Keyed by the podcast's feed URL rather than its row id, with its name and cover copied in, so the
 * numbers survive unsubscribing (and line up again after resubscribing or restoring a backup).
 */
@Entity(tableName = "listening_days", primaryKeys = ["day", "feedUrl"])
data class ListeningDay(
    /** Days since 1970-01-01 in the phone's time zone (see [be.miro.onecast.playback.EpochDay]). */
    val day: Long,
    val feedUrl: String,
    val title: String,
    val artworkUrl: String?,
    /** Real time spent listening, not episode time: an hour at 2× counts as half an hour. */
    val listenedMs: Long,
    /** Time that playing faster than 1× saved. */
    val speedSavedMs: Long,
    /** Time that skipping silence saved. */
    val silenceSavedMs: Long,
)
