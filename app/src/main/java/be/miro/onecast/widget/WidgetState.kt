package be.miro.onecast.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import be.miro.onecast.launcher.LauncherProvider
import be.miro.onecast.playback.PlaybackTileService

/**
 * Snapshot of "what the widget should currently show," persisted so the widget renders
 * correctly even when [be.miro.onecast.playback.PlaybackService] isn't alive
 * (process killed, device rebooted).
 */
data class WidgetState(
    val episodeId: Long,
    val title: String,
    val podcastTitle: String,
    val artworkUrl: String?,
    val isPlaying: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val speed: Float,
    /** When it was at [positionMs] (epoch millis): the launcher counts on from there by itself. */
    val positionAt: Long,
    /** When it was last playing (epoch millis), or 0. */
    val playedAt: Long,
) {
    /** Playback progress in the 0..1000 range the widget's [ProgressBar] expects. */
    val progressPermille: Int
        get() = if (durationMs > 0) ((positionMs * 1000) / durationMs).toInt().coerceIn(0, 1000) else 0

    companion object {
        private const val PREFS_NAME = "widget_state"
        private const val KEY_EPISODE_ID = "episode_id"
        private const val KEY_TITLE = "title"
        private const val KEY_PODCAST_TITLE = "podcast_title"
        private const val KEY_ARTWORK_URL = "artwork_url"
        private const val KEY_IS_PLAYING = "is_playing"
        private const val KEY_POSITION_MS = "position_ms"
        private const val KEY_DURATION_MS = "duration_ms"
        private const val KEY_SPEED = "speed"
        private const val KEY_POSITION_AT = "position_at"
        private const val KEY_PLAYED_AT = "played_at"

        fun update(
            context: Context,
            episodeId: Long,
            title: String,
            podcastTitle: String,
            artworkUrl: String?,
            isPlaying: Boolean,
            positionMs: Long,
            durationMs: Long,
            speed: Float,
        ) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            // The first update after a pause still counts: it was playing until then.
            val wasPlaying = prefs.getBoolean(KEY_IS_PLAYING, false)
            prefs.edit()
                .putLong(KEY_EPISODE_ID, episodeId)
                .putString(KEY_TITLE, title)
                .putString(KEY_PODCAST_TITLE, podcastTitle)
                .putString(KEY_ARTWORK_URL, artworkUrl)
                .putBoolean(KEY_IS_PLAYING, isPlaying)
                .putLong(KEY_POSITION_MS, positionMs)
                .putLong(KEY_DURATION_MS, durationMs)
                .putFloat(KEY_SPEED, speed)
                .putLong(KEY_POSITION_AT, now)
                .apply { if (isPlaying || wasPlaying) putLong(KEY_PLAYED_AT, now) }
                .apply()
        }

        /** Null if no episode has ever played. */
        fun read(context: Context): WidgetState? {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val episodeId = prefs.getLong(KEY_EPISODE_ID, -1L)
            if (episodeId < 0) return null
            return WidgetState(
                episodeId = episodeId,
                title = prefs.getString(KEY_TITLE, "") ?: "",
                podcastTitle = prefs.getString(KEY_PODCAST_TITLE, "") ?: "",
                artworkUrl = prefs.getString(KEY_ARTWORK_URL, null),
                isPlaying = prefs.getBoolean(KEY_IS_PLAYING, false),
                positionMs = prefs.getLong(KEY_POSITION_MS, 0L),
                durationMs = prefs.getLong(KEY_DURATION_MS, 0L),
                speed = prefs.getFloat(KEY_SPEED, 1f),
                positionAt = prefs.getLong(KEY_POSITION_AT, 0L),
                playedAt = prefs.getLong(KEY_PLAYED_AT, 0L),
            )
        }

        /** Back to "nothing playing" — the episode that was loaded is gone (its files deleted). */
        fun clear(context: Context) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().apply()
            LauncherProvider.announceNow(context)
        }

        /**
         * Pushes the saved state to every placed widget, the launcher and the Quick Settings tile. [progressOnly] sends just the moving
         * position (see [OnecastWidgetProvider.refreshProgress]) for the periodic playback ticks.
         */
        fun notifyWidgets(context: Context, progressOnly: Boolean = false) {
            // The Quick Settings tile shows no position, so the periodic ticks don't concern it.
            if (!progressOnly) PlaybackTileService.requestUpdate(context)
            LauncherProvider.announceNow(context)
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, OnecastWidgetProvider::class.java))
            if (ids.isEmpty()) return
            if (progressOnly) {
                OnecastWidgetProvider.refreshProgress(context, manager, ids)
            } else {
                OnecastWidgetProvider.refreshWidgets(context, manager, ids)
            }
        }
    }
}
