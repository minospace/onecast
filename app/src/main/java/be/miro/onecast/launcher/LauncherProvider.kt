package be.miro.onecast.launcher

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.util.Log
import be.miro.onecast.appSettings
import be.miro.onecast.data.ChapterJson
import be.miro.onecast.data.EpisodeHit
import be.miro.onecast.playback.PlaybackService
import be.miro.onecast.podcastRepository
import be.miro.onecast.widget.WidgetState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/**
 * What the user's own launcher (Material Launcher, `be.miro.launcher`) shows of Onecast: podcasts and
 * episodes in its search, and the episode that's playing on the home screen, with buttons.
 *
 *  - `content://<app id>.launcher/now`: one row about the loaded episode, or none. Observers hear of
 *    every change to it.
 *  - `…/search?q=<words>`: podcasts, then episodes.
 *  - `…/shelf`: a few episodes to go on with, before anything is typed.
 *  - [call]: `play` and `queue` an episode, `play_podcast`, `toggle` and `forward`.
 *
 * It's exported, but says what someone listens to, so it only answers [isTrusted] callers. The two
 * apps are released separately: columns and methods may be added, never renamed or removed.
 */
class LauncherProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    // Queries and calls arrive on a binder thread, so waiting for the database here is fine.

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?,
    ): Cursor? {
        val context = trustedContext()
        return when (uri.pathSegments.firstOrNull()) {
            PATH_NOW -> now(context)
            PATH_SEARCH -> search(context, uri.getQueryParameter("q").orEmpty().trim())
            PATH_SHELF -> shelf(context)
            else -> null
        }
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val context = trustedContext()
        val id = arg?.toLongOrNull()
        val done = runBlocking {
            when (method) {
                "play" -> id != null && LauncherPlayback.play(context, id)
                "play_podcast" -> id != null && LauncherPlayback.playPodcast(context, id)
                "toggle" -> LauncherPlayback.toggle(context)
                "forward" -> LauncherPlayback.forward(context)
                "queue" -> context.podcastRepository.getEpisode(id ?: -1L)
                    ?.let { context.podcastRepository.addToQueue(it.id) } != null
                else -> false
            }
        }
        return Bundle().apply { putBoolean("done", done) }
    }

    private fun now(context: Context): Cursor {
        val cursor = MatrixCursor(
            arrayOf(
                "episode_id", "title", "podcast", "is_playing", "position_ms", "duration_ms",
                "speed", "position_at", "played_at", "is_played", "chapters",
            ),
        )
        val state = WidgetState.read(context) ?: return cursor
        val episode = runBlocking { context.podcastRepository.getEpisode(state.episodeId) } ?: return cursor
        cursor.addRow(
            arrayOf<Any>(
                state.episodeId, state.title, state.podcastTitle, state.isPlayingNow.toInt(), state.positionMs,
                state.durationMs.takeIf { it > 0 } ?: episode.durationMs,
                state.speed, state.positionAt, state.playedAt, episode.isPlayed.toInt(), ChapterJson.encode(episode.chapters),
            ),
        )
        return cursor
    }

    private fun search(context: Context, query: String): Cursor {
        val cursor = MatrixCursor(LIST_COLUMNS)
        if (query.isEmpty()) return cursor
        val repository = context.podcastRepository
        runBlocking {
            repository.searchPodcasts(query)
                .filter { WordMatch.startsWord(it.title, query) || WordMatch.startsWord(it.author.orEmpty(), query) }
                .take(MAX_PODCASTS)
                .forEach { cursor.addRow(arrayOf<Any>("podcast", it.id, it.title, it.author.orEmpty(), 0L, 0L, 0, 0, 0L)) }
            repository.findEpisodes(query, SEARCHED_EPISODES)
                .filter { WordMatch.startsWord(it.title, query) || WordMatch.startsWord(it.podcastTitle, query) }
                .take(MAX_EPISODES)
                .forEach { cursor.add(it) }
        }
        return cursor
    }

    /** What was left halfway, then Up Next, then the newest episode. What's playing isn't something to go on with. */
    private fun shelf(context: Context): Cursor {
        val cursor = MatrixCursor(LIST_COLUMNS)
        val repository = context.podcastRepository
        val playing = WidgetState.read(context)?.takeIf { it.isPlayingNow }?.episodeId
        runBlocking {
            val ids = listOf(context.appSettings.lastEpisodeId) +
                repository.observeQueueEpisodeIds().first() +
                repository.observeUnplayed(NEWEST_ON_SHELF).first().map { it.id }
            ids.asSequence().filter { it >= 0 && it != playing }.distinct().take(MAX_ON_SHELF).toList()
                .mapNotNull { repository.getEpisodeHit(it) }
                .filterNot { it.isPlayed }
                .forEach { cursor.add(it) }
        }
        return cursor
    }

    private fun trustedContext(): Context {
        val context = context ?: throw IllegalStateException("Not attached")
        if (!isTrusted(context, Binder.getCallingUid())) throw SecurityException("Only the user's own launcher may ask")
        return context
    }

    /**
     * The launcher, by its signing certificate: a package name alone can be taken by any app on a
     * phone without the launcher. It isn't signed with Onecast's key, so a signature permission
     * wouldn't do.
     */
    private fun isTrusted(context: Context, uid: Int): Boolean {
        if (uid == context.applicationInfo.uid) return true
        // The launcher itself needs Android 12.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        val manager = context.packageManager
        if (manager.getPackagesForUid(uid)?.contains(LAUNCHER) != true) return false
        return LAUNCHER_CERTIFICATES.any { digest ->
            val bytes = digest.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            manager.hasSigningCertificate(LAUNCHER, bytes, PackageManager.CERT_INPUT_SHA256)
        }.also { if (!it) Log.w("LauncherProvider", "$LAUNCHER is signed with a key that isn't listed here") }
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?,
    ): Int = 0

    companion object {
        private const val PATH_NOW = "now"
        private const val PATH_SEARCH = "search"
        private const val PATH_SHELF = "shelf"

        private const val LAUNCHER = "be.miro.launcher"

        /** SHA-256 of the certificates the launcher is signed with; add one here when it gets its own key. */
        private val LAUNCHER_CERTIFICATES = listOf("df5a43d84e8c262caa1344b14670246ff0d318aaf0ffe87a295408006242e402")

        private val LIST_COLUMNS = arrayOf(
            "kind", "id", "title", "podcast", "duration_ms", "position_ms", "is_played", "is_queued", "pub_date",
        )

        private const val MAX_PODCASTS = 3
        private const val MAX_EPISODES = 5
        private const val MAX_ON_SHELF = 8
        private const val NEWEST_ON_SHELF = 3

        /** More than are shown, because the database also finds the words in the middle of others. */
        private const val SEARCHED_EPISODES = 200

        /** Tells the launcher that the loaded episode, or where it is, has changed. Costs nothing when it isn't looking. */
        fun announceNow(context: Context) = context.contentResolver.notifyChange(
            Uri.parse("content://${context.packageName}.launcher/$PATH_NOW"), null,
        )

        /** The snapshot outlives a process that was killed while playing. */
        private val WidgetState.isPlayingNow: Boolean get() = isPlaying && PlaybackService.isRunning

        private fun Boolean.toInt() = if (this) 1 else 0

        private fun MatrixCursor.add(hit: EpisodeHit) = addRow(
            arrayOf<Any>(
                "episode", hit.id, hit.title, hit.podcastTitle, hit.durationMs, hit.positionMs,
                hit.isPlayed.toInt(), hit.isQueued.toInt(), hit.pubDate,
            ),
        )
    }
}
