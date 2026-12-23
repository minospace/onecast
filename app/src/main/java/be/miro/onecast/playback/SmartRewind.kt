package be.miro.onecast.playback

/** How far to go back when an episode is resumed: the longer ago it was heard, the further. */
object SmartRewind {

    private const val MINUTE_MS = 60_000L
    private const val HOUR_MS = 60 * MINUTE_MS

    fun amountMs(awayMs: Long): Long = when {
        awayMs < MINUTE_MS -> 0L
        awayMs < 10 * MINUTE_MS -> 5_000L
        awayMs < HOUR_MS -> 10_000L
        awayMs < 24 * HOUR_MS -> 20_000L
        else -> 30_000L
    }
}
