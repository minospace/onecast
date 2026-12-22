package be.miro.onecast.playback

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import be.miro.onecast.podcastRepository
import com.bumptech.glide.Glide
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Serves podcast and episode covers to whatever browses the library from outside the app. Android
 * Auto only loads artwork from `content://` URIs, not from the web, and nothing outside the app can
 * read a cover the user picked for a podcast of their own.
 *
 * It's exported (the car's process opens it) and read-only, and addressed by database id: it never
 * takes a URL or a path from the caller, so it can't be used to fetch or read anything else.
 */
class ArtworkProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = "image/jpeg"

    /** Called on a binder thread, so waiting for the database and the network here is fine. */
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Read-only: $uri")
        val context = context ?: throw FileNotFoundException(uri.toString())
        val url = artworkUrl(context, uri) ?: throw FileNotFoundException(uri.toString())
        val file = File(File(context.cacheDir, "artwork").apply { mkdirs() }, fileName(url))
        if (!file.exists()) {
            try {
                render(context, url, file)
            } catch (e: Exception) {
                throw FileNotFoundException("$uri: ${e.message}")
            }
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    private fun artworkUrl(context: Context, uri: Uri): String? {
        val id = uri.lastPathSegment?.toLongOrNull() ?: return null
        val repository = context.podcastRepository
        return runBlocking {
            when (uri.pathSegments.firstOrNull()) {
                PATH_PODCAST -> repository.getPodcast(id)?.artworkUrl
                PATH_EPISODE -> repository.getEpisode(id)?.let { episode ->
                    episode.imageUrl ?: repository.getPodcast(episode.podcastId)?.artworkUrl
                }
                else -> null
            }
        }
    }

    private fun render(context: Context, url: String, target: File) {
        val request = Glide.with(context.applicationContext).asBitmap().load(url).centerCrop().submit(SIZE_PX, SIZE_PX)
        // Written beside the target and renamed, so a second request never reads half an image.
        val part = File.createTempFile("art", null, target.parentFile)
        try {
            val bitmap = request.get(LOAD_TIMEOUT_S, TimeUnit.SECONDS)
            part.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            if (!part.renameTo(target)) throw FileNotFoundException("Couldn't store $target")
        } finally {
            part.delete()
            Glide.with(context.applicationContext).clear(request)
        }
    }

    private fun fileName(url: String): String =
        MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
            .joinToString("") { "%02x".format(it) } + ".jpg"

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?,
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?,
    ): Int = 0

    companion object {
        private const val PATH_PODCAST = "podcast"
        private const val PATH_EPISODE = "episode"
        private const val SIZE_PX = 480
        private const val LOAD_TIMEOUT_S = 15L

        fun forPodcast(context: Context, podcastId: Long): Uri = uri(context, PATH_PODCAST, podcastId)
        fun forEpisode(context: Context, episodeId: Long): Uri = uri(context, PATH_EPISODE, episodeId)

        private fun uri(context: Context, path: String, id: Long): Uri =
            ContentUris.withAppendedId(Uri.parse("content://${context.packageName}.artwork/$path"), id)
    }
}
