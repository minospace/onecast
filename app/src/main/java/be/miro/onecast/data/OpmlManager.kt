package be.miro.onecast.data

import android.content.ContentResolver
import android.net.Uri
import android.util.Xml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Subscriptions in and out as OPML, the list format every podcast app reads and writes. Only the
 * subscribed feeds travel — no play state; that's what the JSON backup is for. Podcasts built from
 * the user's own files have no feed, so they're left out.
 */
class OpmlManager(private val database: AppDatabase) {

    class InvalidOpmlException(message: String, cause: Throwable? = null) : Exception(message, cause)

    /** [added] new subscriptions out of [found] feeds in the file. */
    data class ImportResult(val found: Int, val added: Int)

    suspend fun export(resolver: ContentResolver, uri: Uri) = withContext(Dispatchers.IO) {
        val podcasts = database.podcastDao().getAll().filterNot { it.isLocal }.sortedBy { it.title.lowercase() }
        val out = resolver.openOutputStream(uri, "wt") ?: error("Couldn't open $uri for writing")
        out.bufferedWriter().use { writer ->
            val date = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss Z", Locale.US).format(Date())
            writer.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            writer.write("<opml version=\"2.0\">\n")
            writer.write("  <head>\n")
            writer.write("    <title>Onecast subscriptions</title>\n")
            writer.write("    <dateCreated>${escape(date)}</dateCreated>\n")
            writer.write("  </head>\n")
            writer.write("  <body>\n")
            for (p in podcasts) {
                val title = escape(p.title)
                writer.write("    <outline type=\"rss\" text=\"$title\" title=\"$title\" xmlUrl=\"${escape(p.feedUrl)}\" />\n")
            }
            writer.write("  </body>\n")
            writer.write("</opml>\n")
        }
    }

    /**
     * Adds every feed in the file that isn't subscribed yet. The new podcasts are stored stale (never
     * refreshed), with the title from the file, so the next refresh pass fetches each full feed —
     * the import itself stays quick and works offline.
     */
    suspend fun import(resolver: ContentResolver, uri: Uri): ImportResult = withContext(Dispatchers.IO) {
        val feeds = resolver.openInputStream(uri)?.use { input ->
            try {
                parse(input)
            } catch (e: XmlPullParserException) {
                throw InvalidOpmlException("Not XML", e)
            }
        } ?: throw InvalidOpmlException("Couldn't open $uri")

        val podcastDao = database.podcastDao()
        var added = 0
        for ((feedUrl, title) in feeds) {
            if (podcastDao.getByFeedUrl(feedUrl) != null) continue
            val id = podcastDao.insert(Podcast(feedUrl = feedUrl, title = title ?: feedUrl, lastRefreshed = 0))
            if (id > 0) added++
        }
        ImportResult(found = feeds.size, added = added)
    }

    /**
     * Every `<outline>` with an `xmlUrl`, however deeply nested (apps group feeds in folders), once
     * each. A file without an `<opml>` root isn't OPML, whatever its extension.
     */
    private fun parse(input: java.io.InputStream): List<Pair<String, String?>> {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        // HTML entities in titles (&nbsp;, &eacute;) are common in exported OPML; keep them as text.
        runCatching { parser.setFeature("http://xmlpull.org/v1/doc/features.html#relaxed", true) }
        parser.setInput(input, null)
        val feeds = LinkedHashMap<String, String?>()
        var sawRoot = false
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when {
                    parser.name.equals("opml", true) -> sawRoot = true
                    parser.name.equals("outline", true) -> {
                        val url = attribute(parser, "xmlUrl")?.trim()
                        if (url != null && (url.startsWith("http://", true) || url.startsWith("https://", true))) {
                            val title = (attribute(parser, "title") ?: attribute(parser, "text"))?.trim()?.ifEmpty { null }
                            feeds.putIfAbsent(url, title)
                        }
                    }
                }
            }
            event = parser.next()
        }
        if (!sawRoot) throw InvalidOpmlException("No <opml> root")
        return feeds.toList()
    }

    /** OPML attribute names are case-insensitive in practice ("xmlUrl", "xmlurl"). */
    private fun attribute(parser: XmlPullParser, name: String): String? {
        for (i in 0 until parser.attributeCount) {
            if (parser.getAttributeName(i).equals(name, true)) return parser.getAttributeValue(i)
        }
        return null
    }

    private fun escape(value: String): String = buildString(value.length) {
        for (c in value) {
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> if (c >= ' ' || c == '\t') append(c)
            }
        }
    }
}
