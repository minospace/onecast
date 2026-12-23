package be.miro.onecast.ui

import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import be.miro.onecast.R
import be.miro.onecast.data.Episode
import java.io.File

/**
 * Hands a downloaded episode's file to whatever app the user picks — a file manager, another
 * player, a cloud upload. There's no "reveal in folder" on Android: the file lives in this app's
 * private storage (see `download/DownloadStore`), which no other app — file managers included —
 * can browse into. A [FileProvider] read grant plus the system share sheet is the closest
 * equivalent scoped storage allows.
 */
fun shareDownloadedEpisode(context: Context, episode: Episode) {
    val path = episode.downloadPath ?: return
    val file = File(path)
    if (!file.exists()) return

    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    val mimeType = MimeTypeMap.getSingleton()
        .getMimeTypeFromExtension(file.extension.lowercase())
        ?: if (episode.downloadHasVideo) "video/*" else "audio/*"

    val sendIntent = Intent(Intent.ACTION_SEND).apply {
        type = mimeType
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_TITLE, episode.title)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(
        Intent.createChooser(sendIntent, context.getString(R.string.downloads_share)),
    )
}

/** False for an episode of a podcast the user built: its audio is only a file on this phone. */
val Episode.canShareLink: Boolean
    get() = audioUrl.startsWith("http://") || audioUrl.startsWith("https://")

/**
 * Shares a link to the episode's audio that starts at [positionMs]. The time is a media fragment
 * (`#t=754`), which browsers follow when they open an audio file; feeds have no other link that can
 * carry one.
 */
fun shareEpisodeAt(context: Context, episode: Episode, positionMs: Long, note: String) {
    if (!episode.canShareLink) return
    val link = episode.audioUrl.substringBefore('#') + "#t=" + positionMs / 1000
    val moment = listOf(Format.clock(positionMs), note).filter { it.isNotEmpty() }.joinToString(" · ")
    val sendIntent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TITLE, episode.title)
        putExtra(Intent.EXTRA_TEXT, "${episode.title}\n$moment\n$link")
    }
    context.startActivity(Intent.createChooser(sendIntent, context.getString(R.string.bookmark_share)))
}
