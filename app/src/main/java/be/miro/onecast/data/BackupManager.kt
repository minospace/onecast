package be.miro.onecast.data

import android.content.ContentResolver
import android.content.SharedPreferences
import android.net.Uri
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Writes the library to a portable JSON file and reads one back.
 *
 * A backup holds what can't be fetched again: the subscribed feeds, which episodes are played or
 * part-way through, the bookmarks, the Up Next order, the listening stats, and the settings.
 * Episodes are keyed by feed URL + guid
 * (database ids mean nothing on another install), and each stateful episode carries enough of its
 * feed metadata to be recreated even before its feed has been refreshed — or after the feed has
 * dropped it. Untouched episodes are left out; the next refresh brings them back.
 *
 * Not included: podcasts the user built from their own audio files (the audio isn't in the file)
 * and downloaded episodes (downloads stay user-initiated; they can be downloaded again).
 *
 * Import *merges*: podcasts missing here are added, backed-up episode state overwrites the state
 * here, backed-up Up Next entries are appended behind the current queue, and nothing is deleted.
 */
class BackupManager(
    private val database: AppDatabase,
    private val prefs: SharedPreferences,
) {

    class InvalidBackupException(message: String, cause: Throwable? = null) : Exception(message, cause)

    /** What an import changed, for the confirmation shown afterwards. */
    data class ImportResult(val podcastsAdded: Int, val podcastsTotal: Int, val episodesRestored: Int)

    suspend fun export(resolver: ContentResolver, uri: Uri) = withContext(Dispatchers.IO) {
        val json = buildBackup().toString(2)
        val out = resolver.openOutputStream(uri, "wt") ?: error("Couldn't open $uri for writing")
        out.bufferedWriter().use { it.write(json) }
    }

    suspend fun import(resolver: ContentResolver, uri: Uri): ImportResult = withContext(Dispatchers.IO) {
        val text = resolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            ?: throw InvalidBackupException("Couldn't open $uri")
        val root = try {
            JSONObject(text)
        } catch (e: JSONException) {
            throw InvalidBackupException("Not a JSON file", e)
        }
        if (root.optString(KEY_FORMAT) != FORMAT) throw InvalidBackupException("Not an Onecast backup")
        if (root.optInt(KEY_VERSION) > VERSION) throw InvalidBackupException("Made by a newer Onecast")
        val result = restoreLibrary(root)
        root.optJSONObject(KEY_SETTINGS)?.let(::restoreSettings)
        result
    }

    // ── Export ─────────────────────────────────────────────────────────────

    private suspend fun buildBackup(): JSONObject {
        val podcasts = database.podcastDao().getAll().filterNot { it.isLocal }
        val episodes = database.episodeDao().getWithStateForBackup().groupBy { it.podcastId }
        val bookmarks = database.bookmarkDao().getAll().groupBy { it.episodeId }
        val episodeKeys = HashMap<Long, Pair<String, String>>()

        val podcastsJson = JSONArray()
        for (podcast in podcasts) {
            val episodesJson = JSONArray()
            for (e in episodes[podcast.id].orEmpty()) {
                episodeKeys[e.id] = podcast.feedUrl to e.guid
                episodesJson.put(
                    JSONObject()
                        .put("guid", e.guid)
                        .put("title", e.title)
                        .putOpt("description", e.description)
                        .put("audioUrl", e.audioUrl)
                        .putOpt("videoUrl", e.videoUrl)
                        .put("pubDate", e.pubDate)
                        .put("durationMs", e.durationMs)
                        .putOpt("imageUrl", e.imageUrl)
                        .putOpt("chaptersUrl", e.chaptersUrl)
                        .putOpt("transcriptUrl", e.transcriptUrl)
                        .putOpt("transcriptType", e.transcriptType)
                        .put("played", e.isPlayed)
                        .put("positionMs", e.positionMs)
                        .putOpt("bookmarks", bookmarks[e.id]?.let(::buildBookmarks)),
                )
            }
            podcastsJson.put(
                JSONObject()
                    .put("feedUrl", podcast.feedUrl)
                    .put("title", podcast.title)
                    .putOpt("author", podcast.author)
                    .putOpt("description", podcast.description)
                    .putOpt("artworkUrl", podcast.artworkUrl)
                    .put("reverseQueue", podcast.reverseQueue)
                    .put("playbackSpeed", podcast.playbackSpeed.toDouble())
                    .put("skipIntroSeconds", podcast.skipIntroSeconds)
                    .put("skipOutroSeconds", podcast.skipOutroSeconds)
                    .put("notifyNewEpisodes", podcast.notifyNewEpisodes)
                    .put("episodes", episodesJson),
            )
        }

        // Up Next in play order; a queued local-podcast episode isn't in the backup, so it's skipped.
        val queueJson = JSONArray()
        for (item in database.queueDao().getAll()) {
            val (feedUrl, guid) = episodeKeys[item.episodeId] ?: continue
            queueJson.put(JSONObject().put("feedUrl", feedUrl).put("guid", guid))
        }

        return JSONObject()
            .put(KEY_FORMAT, FORMAT)
            .put(KEY_VERSION, VERSION)
            .put("exportedAt", System.currentTimeMillis())
            .put("podcasts", podcastsJson)
            .put("queue", queueJson)
            .put("listening", buildListening())
            .put(KEY_SETTINGS, buildSettings())
    }

    private fun buildBookmarks(bookmarks: List<Bookmark>): JSONArray {
        val json = JSONArray()
        for (b in bookmarks) {
            json.put(
                JSONObject().put("positionMs", b.positionMs).put("note", b.note).put("createdAt", b.createdAt),
            )
        }
        return json
    }

    private suspend fun buildListening(): JSONArray {
        val json = JSONArray()
        for (row in database.listeningDao().getAll()) {
            json.put(
                JSONObject()
                    .put("day", row.day)
                    .put("feedUrl", row.feedUrl)
                    .put("title", row.title)
                    .putOpt("artworkUrl", row.artworkUrl)
                    .put("listenedMs", row.listenedMs)
                    .put("speedSavedMs", row.speedSavedMs)
                    .put("silenceSavedMs", row.silenceSavedMs),
            )
        }
        return json
    }

    /** Each preference as `{type, value}`, so it reads back as the same type it was written. */
    private fun buildSettings(): JSONObject {
        val json = JSONObject()
        for ((key, value) in prefs.all) {
            if (key in SETTINGS_NOT_BACKED_UP) continue
            val entry = when (value) {
                is Boolean -> JSONObject().put("type", "boolean").put("value", value)
                is String -> JSONObject().put("type", "string").put("value", value)
                is Int -> JSONObject().put("type", "int").put("value", value)
                is Long -> JSONObject().put("type", "long").put("value", value)
                is Float -> JSONObject().put("type", "float").put("value", value.toDouble())
                is Set<*> -> JSONObject().put("type", "stringSet")
                    .put("value", JSONArray(value.filterIsInstance<String>()))
                else -> null
            } ?: continue
            json.put(key, entry)
        }
        return json
    }

    // ── Import ─────────────────────────────────────────────────────────────

    private suspend fun restoreLibrary(root: JSONObject): ImportResult {
        val podcastDao = database.podcastDao()
        val episodeDao = database.episodeDao()
        val queueDao = database.queueDao()
        var added = 0
        var total = 0
        var restored = 0

        database.withTransaction {
            val podcastIds = HashMap<String, Long>()
            val podcastsJson = root.optJSONArray("podcasts") ?: JSONArray()
            for (i in 0 until podcastsJson.length()) {
                val p = podcastsJson.optJSONObject(i) ?: continue
                val feedUrl = p.optString("feedUrl").takeIf { it.isNotBlank() } ?: continue
                val reverse = p.optBoolean("reverseQueue")
                // Absent from backups made before per-podcast settings: "off" for all three.
                val speed = p.optDouble("playbackSpeed", 0.0).toFloat().takeIf { it in 0.25f..4f } ?: 0f
                val intro = p.optInt("skipIntroSeconds").coerceAtLeast(0)
                val outro = p.optInt("skipOutroSeconds").coerceAtLeast(0)
                val existing = podcastDao.getByFeedUrl(feedUrl)
                val podcastId = if (existing != null) {
                    // A user-created podcast can't collide with a real feed URL; don't touch it if it somehow does.
                    if (existing.isLocal) continue
                    if (existing.reverseQueue != reverse) podcastDao.setReverseQueue(existing.id, reverse)
                    podcastDao.setPlaybackSettings(existing.id, speed, intro, outro)
                    // Older backups don't say: leave the choice made here alone.
                    if (p.has("notifyNewEpisodes")) {
                        podcastDao.setNotifyNewEpisodes(existing.id, p.optBoolean("notifyNewEpisodes"))
                    }
                    existing.id
                } else {
                    added++
                    // lastRefreshed = 0 makes it stale, so the next refresh pass fetches the full feed.
                    podcastDao.insert(
                        Podcast(
                            feedUrl = feedUrl,
                            title = p.optString("title").ifBlank { feedUrl },
                            author = p.optStringOrNull("author"),
                            description = p.optStringOrNull("description"),
                            artworkUrl = p.optStringOrNull("artworkUrl"),
                            lastRefreshed = 0,
                            reverseQueue = reverse,
                            playbackSpeed = speed,
                            skipIntroSeconds = intro,
                            skipOutroSeconds = outro,
                            notifyNewEpisodes = p.optBoolean("notifyNewEpisodes"),
                        ),
                    )
                }
                total++
                podcastIds[feedUrl] = podcastId

                val episodesJson = p.optJSONArray("episodes") ?: continue
                val bookmarksByGuid = HashMap<String, JSONArray>()
                val parsed = (0 until episodesJson.length()).mapNotNull { j ->
                    val e = episodesJson.optJSONObject(j) ?: return@mapNotNull null
                    val guid = e.optString("guid").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val audioUrl = e.optString("audioUrl").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    e.optJSONArray("bookmarks")?.let { bookmarksByGuid[guid] = it }
                    Episode(
                        podcastId = podcastId,
                        guid = guid,
                        title = e.optString("title").ifBlank { guid },
                        description = e.optStringOrNull("description"),
                        audioUrl = audioUrl,
                        videoUrl = e.optStringOrNull("videoUrl"),
                        pubDate = e.optLong("pubDate"),
                        durationMs = e.optLong("durationMs"),
                        imageUrl = e.optStringOrNull("imageUrl"),
                        chaptersUrl = e.optStringOrNull("chaptersUrl"),
                        transcriptUrl = e.optStringOrNull("transcriptUrl"),
                        transcriptType = e.optStringOrNull("transcriptType"),
                        isPlayed = e.optBoolean("played"),
                        positionMs = e.optLong("positionMs").coerceAtLeast(0),
                    )
                }
                // Missing episodes are created as-is; ones already here keep their feed data and
                // take the backed-up play state.
                episodeDao.insertAll(parsed)
                for (e in parsed) {
                    val id = episodeDao.idForGuid(podcastId, e.guid) ?: continue
                    episodeDao.setPlayState(id, e.isPlayed, if (e.isPlayed) 0 else e.positionMs)
                    bookmarksByGuid[e.guid]?.let { restoreBookmarks(id, it) }
                    restored++
                }
            }

            // Up Next: append the backed-up order behind whatever is queued here already.
            val queueJson = root.optJSONArray("queue") ?: JSONArray()
            var position = (queueDao.maxPosition() ?: 0L) + QUEUE_STEP
            for (i in 0 until queueJson.length()) {
                val q = queueJson.optJSONObject(i) ?: continue
                val podcastId = podcastIds[q.optString("feedUrl")] ?: continue
                val episodeId = episodeDao.idForGuid(podcastId, q.optString("guid")) ?: continue
                queueDao.insert(QueueItem(episodeId, position)) // IGNORE: already queued stays put
                position += QUEUE_STEP
            }

            val listeningJson = root.optJSONArray("listening") ?: JSONArray()
            for (i in 0 until listeningJson.length()) {
                val l = listeningJson.optJSONObject(i) ?: continue
                val feedUrl = l.optString("feedUrl").takeIf { it.isNotBlank() } ?: continue
                database.listeningDao().merge(
                    ListeningDay(
                        day = l.optLong("day"),
                        feedUrl = feedUrl,
                        title = l.optString("title").ifBlank { feedUrl },
                        artworkUrl = l.optStringOrNull("artworkUrl"),
                        listenedMs = l.optLong("listenedMs").coerceAtLeast(0),
                        speedSavedMs = l.optLong("speedSavedMs").coerceAtLeast(0),
                        silenceSavedMs = l.optLong("silenceSavedMs").coerceAtLeast(0),
                    ),
                )
            }
        }
        return ImportResult(added, total, restored)
    }

    /** Adds the backed-up bookmarks that aren't here yet, so restoring twice doesn't double them. */
    private suspend fun restoreBookmarks(episodeId: Long, json: JSONArray) {
        val dao = database.bookmarkDao()
        val here = dao.getForEpisode(episodeId).mapTo(HashSet()) { it.positionMs to it.createdAt }
        for (i in 0 until json.length()) {
            val b = json.optJSONObject(i) ?: continue
            val bookmark = Bookmark(
                episodeId = episodeId,
                positionMs = b.optLong("positionMs").coerceAtLeast(0),
                note = b.optString("note"),
                createdAt = b.optLong("createdAt"),
            )
            if (here.add(bookmark.positionMs to bookmark.createdAt)) dao.insert(bookmark)
        }
    }

    private fun restoreSettings(json: JSONObject) {
        val editor = prefs.edit()
        for (key in json.keys()) {
            if (key in SETTINGS_NOT_BACKED_UP) continue
            val entry = json.optJSONObject(key) ?: continue
            when (entry.optString("type")) {
                "boolean" -> editor.putBoolean(key, entry.optBoolean("value"))
                "string" -> editor.putString(key, entry.optString("value"))
                "int" -> editor.putInt(key, entry.optInt("value"))
                "long" -> editor.putLong(key, entry.optLong("value"))
                "float" -> editor.putFloat(key, entry.optDouble("value").toFloat())
                "stringSet" -> {
                    val array = entry.optJSONArray("value") ?: continue
                    editor.putStringSet(key, (0 until array.length()).mapTo(HashSet()) { array.optString(it) })
                }
            }
        }
        editor.commit()
    }

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }

    private companion object {
        const val KEY_FORMAT = "format"
        const val KEY_VERSION = "version"
        const val KEY_SETTINGS = "settings"
        const val FORMAT = "onecast-backup"
        const val VERSION = 1

        /** Spacing between appended queue positions, matching `PodcastRepository.addToQueue`. */
        const val QUEUE_STEP = 1L

        /** Per-device state, not a preference: which episode this install had loaded. */
        val SETTINGS_NOT_BACKED_UP = setOf("last_episode_id")
    }
}
