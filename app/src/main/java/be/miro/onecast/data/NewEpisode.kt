package be.miro.onecast.data

/**
 * A row of the New episodes screen. Only what the row shows: that list spans every subscription and
 * is re-read on each write to the episodes table, so it leaves out the (often long) show notes.
 */
data class NewEpisode(
    val id: Long,
    val podcastId: Long,
    val title: String,
    val imageUrl: String?,
    val pubDate: Long,
    val durationMs: Long,
    val positionMs: Long,
    val podcastTitle: String,
    val podcastArtwork: String?,
)
