package be.miro.onecast.data

/** An episode as a search result outside the app: only what's shown, without the (often long) show notes. */
data class EpisodeHit(
    val id: Long,
    val title: String,
    val podcastTitle: String,
    val durationMs: Long,
    val positionMs: Long,
    val isPlayed: Boolean,
    val isQueued: Boolean,
    val pubDate: Long,
)
