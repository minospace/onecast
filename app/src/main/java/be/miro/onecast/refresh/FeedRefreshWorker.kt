package be.miro.onecast.refresh

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import be.miro.onecast.appSettings
import be.miro.onecast.podcastRepository
import java.util.concurrent.TimeUnit

/**
 * Refreshes the subscribed feeds once a day while the app is closed, and notifies about new episodes
 * of the podcasts the user asked to hear about ([be.miro.onecast.data.Podcast.notifyNewEpisodes]).
 *
 * It only refreshes. Nothing is ever downloaded from here: downloads are always the user's own.
 */
class FeedRefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val repository = applicationContext.podcastRepository
        // Notified feed by feed: if the system cuts the job short, the episodes stored so far have
        // been announced (they won't count as new next time).
        val reachedAny = repository.refreshStalePodcasts { podcastId, episodes ->
            val podcast = repository.getPodcast(podcastId)
            if (podcast?.notifyNewEpisodes == true) {
                EpisodeNotifications.notifyNew(applicationContext, podcast, episodes)
            }
        }
        // Not one feed answered: the network is there but doesn't work. Try again a little later,
        // but not all day.
        return if (reachedAny || runAttemptCount >= MAX_RETRIES) Result.success() else Result.retry()
    }

    companion object {
        private const val WORK_NAME = "feed_refresh"
        private const val MAX_RETRIES = 3

        /** Schedules or cancels the daily refresh to match the setting. Safe to call every app start. */
        fun sync(context: Context) {
            val manager = WorkManager.getInstance(context)
            if (!context.appSettings.backgroundRefresh) {
                manager.cancelUniqueWork(WORK_NAME)
                return
            }
            val request = PeriodicWorkRequestBuilder<FeedRefreshWorker>(1, TimeUnit.DAYS)
                // Opening the app has just refreshed everything; the first turn comes a day later.
                .setInitialDelay(1, TimeUnit.DAYS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .setRequiresBatteryNotLow(true)
                        .build(),
                )
                .build()
            // KEEP: an app start mustn't push the next refresh back another day.
            manager.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
