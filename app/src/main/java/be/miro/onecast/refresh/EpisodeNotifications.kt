package be.miro.onecast.refresh

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import be.miro.onecast.R
import be.miro.onecast.data.Episode
import be.miro.onecast.data.Podcast
import be.miro.onecast.ui.MainActivity
import be.miro.onecast.ui.podcast.PodcastActivity
import com.bumptech.glide.Glide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** "New episode" notifications: one per podcast, opening that podcast. */
object EpisodeNotifications {

    private const val CHANNEL = "new_episodes"
    private const val ID = 4400
    private const val MAX_LINES = 5
    private const val ARTWORK_PX = 256
    private const val ARTWORK_TIMEOUT_S = 10L

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                context.getString(R.string.new_episodes_channel),
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
    }

    /** False when the user has notifications off, for the whole app or for new episodes only. */
    fun areAllowed(context: Context): Boolean {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        ensureChannel(context)
        return manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    /** The system screen where the user can turn them back on. */
    fun settingsIntent(context: Context): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        }

    suspend fun notifyNew(context: Context, podcast: Podcast, episodes: List<Episode>) {
        if (episodes.isEmpty() || !areAllowed(context)) return
        val newestFirst = episodes.sortedByDescending { it.pubDate }
        val newest = newestFirst.first()
        val builder = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_new_episodes)
            .setContentTitle(podcast.title)
            .setLargeIcon(loadArtwork(context, newest.imageUrl ?: podcast.artworkUrl))
            .setContentIntent(openPodcast(context, podcast.id))
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
        if (newestFirst.size == 1) {
            builder.setContentText(newest.title)
                .setStyle(NotificationCompat.BigTextStyle().bigText(newest.title))
        } else {
            val count = context.resources
                .getQuantityString(R.plurals.new_episodes_count, newestFirst.size, newestFirst.size)
            val lines = NotificationCompat.InboxStyle()
            newestFirst.take(MAX_LINES).forEach { lines.addLine(it.title) }
            if (newestFirst.size > MAX_LINES) {
                lines.setSummaryText(context.getString(R.string.new_episodes_more, newestFirst.size - MAX_LINES))
            }
            builder.setContentText(count).setStyle(lines)
        }
        // The permission can be withdrawn at any moment; then there's simply nothing to show.
        runCatching { NotificationManagerCompat.from(context).notify(tag(podcast.id), ID, builder.build()) }
    }

    /** The user is looking at the podcast: its notification has done its job. */
    fun clear(context: Context, podcastId: Long) =
        NotificationManagerCompat.from(context).cancel(tag(podcastId), ID)

    private suspend fun loadArtwork(context: Context, url: String?): Bitmap? = withContext(Dispatchers.IO) {
        if (url == null) return@withContext null
        // Only decoration: without it the notification goes out all the same.
        runCatching {
            Glide.with(context.applicationContext).asBitmap().load(url).centerCrop()
                .submit(ARTWORK_PX, ARTWORK_PX).get(ARTWORK_TIMEOUT_S, TimeUnit.SECONDS)
        }.getOrNull()
    }

    /** Opens the podcast with Home behind it, so Back leads into the app. */
    private fun openPodcast(context: Context, podcastId: Long): PendingIntent =
        PendingIntent.getActivities(
            context,
            0,
            arrayOf(
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                // The data makes each podcast's PendingIntent its own; extras alone don't.
                PodcastActivity.intent(context, podcastId).setData(Uri.parse("onecast:podcast/$podcastId")),
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    // Per podcast by tag, not id: see DownloadNotifications.failureTag.
    private fun tag(podcastId: Long): String = "new_episodes_$podcastId"
}
