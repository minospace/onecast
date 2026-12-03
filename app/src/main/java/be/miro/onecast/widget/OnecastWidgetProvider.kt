package be.miro.onecast.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import be.miro.onecast.R
import be.miro.onecast.playback.PlaybackService
import be.miro.onecast.ui.Format
import be.miro.onecast.ui.MainActivity
import be.miro.onecast.ui.player.PlayerActivity
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.bitmap.RoundedCorners
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Compact home-screen widget: artwork, current/last episode, play/pause + skip-forward. */
class OnecastWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        refreshWidgets(context, manager, ids)
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_TOGGLE -> handleAction(context) { if (it.isPlaying) it.pause() else it.play() }
            ACTION_SKIP_FORWARD -> handleAction(context) { it.seekForward() }
            ACTION_SKIP_BACK -> handleAction(context) { it.seekBack() }
            else -> super.onReceive(context, intent)
        }
    }

    /**
     * Connects a one-shot [MediaController] to issue a single command. [goAsync] extends the
     * receiver's lifetime past `onReceive` returning, since the connection is asynchronous; a
     * timeout guards against a hung connection leaking the pending result.
     */
    private fun handleAction(context: Context, action: (MediaController) -> Unit) {
        val pendingResult = goAsync()
        // A BroadcastReceiver's own Context is bind-restricted; MediaController.buildAsync()
        // binds to PlaybackService internally, so it needs the real application Context.
        val appContext = context.applicationContext
        val token = SessionToken(appContext, ComponentName(appContext, PlaybackService::class.java))
        val future = MediaController.Builder(appContext, token).buildAsync()
        val timeoutHandler = Handler(Looper.getMainLooper())
        // Both paths below end the broadcast, and the timeout's cancel() itself fires the future's
        // listener — finishing a PendingResult twice throws, so only the first one gets to.
        var finished = false
        fun finishOnce() {
            if (finished) return
            finished = true
            pendingResult.finish()
        }
        val timeoutRunnable = Runnable {
            // releaseFuture rather than cancel: if the controller connected a moment ago, cancel()
            // is a no-op and the listener below (seeing [finished]) would never release it.
            MediaController.releaseFuture(future)
            finishOnce()
        }
        timeoutHandler.postDelayed(timeoutRunnable, ACTION_TIMEOUT_MS)
        future.addListener(
            {
                timeoutHandler.removeCallbacks(timeoutRunnable)
                if (!finished) {
                    runCatching { future.get() }.getOrNull()?.let { controller ->
                        action(controller)
                        controller.release()
                    }
                }
                finishOnce()
            },
            ContextCompat.getMainExecutor(context),
        )
    }

    companion object {
        const val ACTION_TOGGLE = "be.miro.onecast.widget.ACTION_TOGGLE"
        const val ACTION_SKIP_FORWARD = "be.miro.onecast.widget.ACTION_SKIP_FORWARD"
        const val ACTION_SKIP_BACK = "be.miro.onecast.widget.ACTION_SKIP_BACK"
        private const val ACTION_TIMEOUT_MS = 5_000L
        private const val ART_SIZE_PX = 220
        // Width of the artwork slot in the layout; the bitmap is decoded larger than the slot, so
        // the corner radius has to be scaled into bitmap space to match the placeholder behind it.
        private const val ART_SLOT_DP = 56f
        // Inset applied to the artwork slot only in the empty state, so the Onecast mark doesn't
        // touch the rounded edges; real artwork fills the slot edge-to-edge (padding 0).
        private const val EMPTY_ART_PADDING_DP = 10

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        // The service pushes a widget refresh every ~5s while playing (progress ticks), but the
        // artwork itself rarely changes. Cache the last bitmap so those refreshes reuse it instead
        // of blanking the art and re-fetching it from Glide every time, which caused a visible
        // flicker loop on the home-screen widget for as long as something was playing.
        @Volatile
        private var cachedArtwork: Pair<String, Bitmap>? = null

        fun refreshWidgets(context: Context, manager: AppWidgetManager, ids: IntArray) {
            val state = WidgetState.read(context)
            val cached = cachedArtwork
            val artwork = if (state?.artworkUrl != null && cached?.first == state.artworkUrl) {
                cached.second
            } else {
                null
            }
            for (id in ids) {
                manager.updateAppWidget(id, buildViews(context, state, artwork))
            }
            if (state?.artworkUrl != null && artwork == null) {
                loadArtworkAndUpdate(context, manager, ids, state)
            }
        }

        /**
         * The periodic tick while playing: only the position moved, so send just the progress views
         * as a partial update. A full [buildViews] re-sends the artwork bitmap to the launcher and
         * makes it re-apply the whole layout every few seconds for the length of an episode.
         */
        fun refreshProgress(context: Context, manager: AppWidgetManager, ids: IntArray) {
            val state = WidgetState.read(context) ?: return
            val views = RemoteViews(context.packageName, R.layout.widget_podcast)
            applyProgress(views, state)
            for (id in ids) manager.partiallyUpdateAppWidget(id, views)
        }

        private fun applyProgress(views: RemoteViews, state: WidgetState) {
            if (state.durationMs > 0) {
                views.setViewVisibility(R.id.widget_time_row, View.VISIBLE)
                views.setProgressBar(R.id.widget_progress, 1000, state.progressPermille, false)
                views.setTextViewText(R.id.widget_elapsed, Format.clock(state.positionMs))
                views.setTextViewText(R.id.widget_duration, Format.clock(state.durationMs))
            } else {
                views.setViewVisibility(R.id.widget_time_row, View.GONE)
            }
        }

        private fun loadArtworkAndUpdate(
            context: Context,
            manager: AppWidgetManager,
            ids: IntArray,
            state: WidgetState,
        ) {
            val artworkUrl = state.artworkUrl ?: return
            scope.launch {
                val bitmap = runCatching {
                    Glide.with(context.applicationContext)
                        .asBitmap()
                        .load(artworkUrl)
                        .transform(RoundedCorners(artCornerRadiusPx(context)))
                        .submit(ART_SIZE_PX, ART_SIZE_PX)
                        .get()
                }.getOrNull()
                if (bitmap != null) {
                    cachedArtwork = artworkUrl to bitmap
                    // Rendered from the state as it is now, not as it was when the load began: the
                    // play/pause icon may have flipped meanwhile, and a stale snapshot would put the
                    // wrong one back. Skipped if another episode's artwork is wanted by now.
                    val current = WidgetState.read(context) ?: return@launch
                    if (current.artworkUrl != artworkUrl) return@launch
                    for (id in ids) manager.updateAppWidget(id, buildViews(context, current, bitmap))
                }
            }
        }

        /** [R.dimen.widget_art_radius] expressed in the decoded bitmap's pixel space. */
        private fun artCornerRadiusPx(context: Context): Int {
            val metrics = context.resources.displayMetrics
            val radiusDp = context.resources.getDimension(R.dimen.widget_art_radius) / metrics.density
            return (radiusDp * ART_SIZE_PX / ART_SLOT_DP).toInt()
        }

        private fun buildViews(context: Context, state: WidgetState?, artwork: Bitmap?): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_podcast)
            if (state == null) {
                views.setTextViewText(R.id.widget_title, context.getString(R.string.widget_empty_title))
                views.setTextViewText(R.id.widget_subtitle, context.getString(R.string.widget_empty_subtitle))
                // Show the Onecast mark, inset from the rounded slot edges.
                val pad = (EMPTY_ART_PADDING_DP * context.resources.displayMetrics.density).toInt()
                views.setImageViewResource(R.id.widget_art, R.drawable.ic_widget_logo)
                views.setViewPadding(R.id.widget_art, pad, pad, pad, pad)
                views.setViewVisibility(R.id.widget_play_pause, View.GONE)
                views.setViewVisibility(R.id.widget_skip_back, View.GONE)
                views.setViewVisibility(R.id.widget_skip_forward, View.GONE)
                views.setViewVisibility(R.id.widget_time_row, View.GONE)
                views.setOnClickPendingIntent(R.id.widget_root, openActivityIntent(context, MainActivity::class.java))
                return views
            }
            views.setTextViewText(R.id.widget_title, state.title)
            views.setTextViewText(R.id.widget_subtitle, state.podcastTitle)
            views.setViewVisibility(R.id.widget_play_pause, View.VISIBLE)
            views.setViewVisibility(R.id.widget_skip_back, View.VISIBLE)
            views.setViewVisibility(R.id.widget_skip_forward, View.VISIBLE)
            views.setImageViewResource(
                R.id.widget_play_pause,
                if (state.isPlaying) R.drawable.ic_pause_rounded else R.drawable.ic_play_rounded,
            )
            applyProgress(views, state)
            // Real artwork fills the slot edge-to-edge (no empty-state inset); until the bitmap
            // arrives, clear the slot so the rounded placeholder shows instead of the last logo.
            views.setViewPadding(R.id.widget_art, 0, 0, 0, 0)
            if (artwork != null) {
                views.setImageViewBitmap(R.id.widget_art, artwork)
            } else {
                views.setImageViewResource(R.id.widget_art, android.R.color.transparent)
            }
            views.setOnClickPendingIntent(R.id.widget_root, openActivityIntent(context, PlayerActivity::class.java))
            views.setOnClickPendingIntent(R.id.widget_play_pause, actionIntent(context, ACTION_TOGGLE))
            views.setOnClickPendingIntent(R.id.widget_skip_back, actionIntent(context, ACTION_SKIP_BACK))
            views.setOnClickPendingIntent(R.id.widget_skip_forward, actionIntent(context, ACTION_SKIP_FORWARD))
            return views
        }

        private fun openActivityIntent(context: Context, activity: Class<*>): PendingIntent =
            PendingIntent.getActivity(
                context,
                0,
                Intent(context, activity),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        private fun actionIntent(context: Context, action: String): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                action.hashCode(),
                Intent(context, OnecastWidgetProvider::class.java).setAction(action),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
    }
}
