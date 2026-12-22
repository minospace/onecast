package be.miro.onecast.ui.stats

import be.miro.onecast.data.DayTotal

/** The numbers on the Listening stats screen, worked out from the per-day totals. */
data class ListeningStats(
    /** The last seven days, oldest first, ending today; days without listening are 0. */
    val week: List<Day>,
    val weekMs: Long,
    val totalMs: Long,
    val speedSavedMs: Long,
    val silenceSavedMs: Long,
    val streak: Int,
    val longestStreak: Int,
) {
    data class Day(val epochDay: Long, val listenedMs: Long)

    companion object {
        /** Less than this in a day (a mis-tap) doesn't keep a streak going. */
        private const val STREAK_MIN_MS = 60_000L

        fun from(days: List<DayTotal>, today: Long): ListeningStats {
            val byDay = days.associate { it.day to it.listenedMs }
            val week = (today - 6..today).map { Day(it, byDay[it] ?: 0L) }

            val active = days.filter { it.listenedMs >= STREAK_MIN_MS }.map { it.day }.sorted()
            var longest = 0
            var run = 0
            var previous = Long.MIN_VALUE
            for (day in active) {
                run = if (day == previous + 1) run + 1 else 1
                longest = maxOf(longest, run)
                previous = day
            }
            // Still alive if yesterday counted: today isn't over yet.
            val current = if (active.isNotEmpty() && previous >= today - 1) run else 0

            return ListeningStats(
                week = week,
                weekMs = week.sumOf { it.listenedMs },
                totalMs = days.sumOf { it.listenedMs },
                speedSavedMs = days.sumOf { it.speedSavedMs },
                silenceSavedMs = days.sumOf { it.silenceSavedMs },
                streak = current,
                longestStreak = longest,
            )
        }
    }
}
