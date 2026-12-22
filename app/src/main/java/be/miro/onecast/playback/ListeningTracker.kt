package be.miro.onecast.playback

import java.util.TimeZone

/**
 * Measures listening for the stats screen: real time spent, and how much of it playing faster and
 * skipping silence saved.
 *
 * It follows one *run* at a time — an uninterrupted stretch of one episode at one speed. The service
 * [stop]s the run at anything that breaks it (pause, seek, another episode, a new speed) and
 * [start]s the next, so within a run the position only moves by playing. Whatever it moved beyond
 * `time × speed` is silence that was skipped.
 *
 * [record] gets what was added since it was last called, never a running total.
 */
class ListeningTracker(
    private val record: (episodeId: Long, listenedMs: Long, speedSavedMs: Long, silenceSavedMs: Long) -> Unit,
) {
    private class Run(
        val episodeId: Long,
        val startPosition: Long,
        val startedAt: Long,
        val speed: Float,
        val skipsSilence: Boolean,
    ) {
        // What this run has reported so far. Each report is the run's total minus these, so rounding
        // and position jitter don't add up over the flushes of a long episode.
        var listened = 0L
        var speedSaved = 0L
        var silenceSaved = 0L
    }

    private var run: Run? = null

    /** [now] is a monotonic clock (`SystemClock.elapsedRealtime`), here and below. */
    fun start(episodeId: Long, positionMs: Long, speed: Float, skipsSilence: Boolean, now: Long) {
        run = Run(episodeId, positionMs, now, speed, skipsSilence)
    }

    /** Ends the run at [positionMs]; does nothing when none is going. */
    fun stop(positionMs: Long, now: Long) {
        report(positionMs, now)
        run = null
    }

    /** Reports a long run part-way, so a killed process loses a minute of it at most. */
    fun flushIfDue(positionMs: Long, now: Long) {
        val r = run ?: return
        if (now - r.startedAt - r.listened >= FLUSH_INTERVAL_MS) report(positionMs, now)
    }

    private fun report(positionMs: Long, now: Long) {
        val r = run ?: return
        val listened = (now - r.startedAt).coerceAtLeast(r.listened)
        val speedSaved = (listened * (r.speed - 1.0)).toLong().coerceAtLeast(r.speedSaved)
        val silenceSaved = if (r.skipsSilence) {
            (positionMs - r.startPosition - (listened * r.speed.toDouble()).toLong()).coerceAtLeast(r.silenceSaved)
        } else {
            0L
        }
        if (listened > r.listened) {
            record(r.episodeId, listened - r.listened, speedSaved - r.speedSaved, silenceSaved - r.silenceSaved)
        }
        r.listened = listened
        r.speedSaved = speedSaved
        r.silenceSaved = silenceSaved
    }

    private companion object {
        const val FLUSH_INTERVAL_MS = 60_000L
    }
}

/** Calendar days as a plain number, without java.time (which needs API 26; the app supports 23). */
object EpochDay {
    const val DAY_MS = 24L * 60 * 60 * 1000

    /** Days since 1970-01-01 of [timeMs] on the wall calendar of the phone's time zone. */
    fun of(timeMs: Long, zone: TimeZone = TimeZone.getDefault()): Long =
        (timeMs + zone.getOffset(timeMs)).floorDiv(DAY_MS)
}
