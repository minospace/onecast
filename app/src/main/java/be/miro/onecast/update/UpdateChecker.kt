package be.miro.onecast.update

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.io.IOException

/** A release on GitHub that is newer than the installed app. */
data class AppUpdate(
    val versionName: String,
    val versionCode: Long,
    val isBeta: Boolean,
    /** The release description, cleaned of Markdown so it reads in a plain dialog. */
    val notes: String,
    val apkUrl: String,
    val apkName: String,
    val sizeBytes: Long,
    /** Lowercase hex SHA-256 of the APK as GitHub reports it, or null if it didn't. */
    val sha256: String?,
    val pageUrl: String,
)

/**
 * Looks for a newer build among the GitHub releases of the (public) Onecast repository.
 *
 * Every release carries one APK named `Onecast-<versionName>-<versionCode>.apk`; the version code
 * in that name is what gets compared with the installed app's, because release titles and tags
 * ("v2.10.0 beta 5") don't order reliably. Pre-releases are betas and only count when asked for.
 */
class UpdateChecker(private val client: OkHttpClient) {

    /** Thrown when GitHub can't be reached or answers with something unusable. */
    class CheckFailedException(message: String, cause: Throwable? = null) : IOException(message, cause)

    /** The newest release with a higher version code than [installedCode], or null if none. */
    suspend fun findUpdate(installedCode: Long, includeBeta: Boolean): AppUpdate? =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(RELEASES_URL)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .build()
            val body = try {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw CheckFailedException("GitHub answered HTTP ${response.code}")
                    }
                    response.body?.string() ?: throw CheckFailedException("Empty response from GitHub")
                }
            } catch (e: CheckFailedException) {
                throw e
            } catch (e: IOException) {
                throw CheckFailedException("Couldn't reach GitHub", e)
            }
            val releases = try {
                parse(body)
            } catch (e: Exception) {
                throw CheckFailedException("Couldn't read GitHub's answer", e)
            }
            releases
                .filter { includeBeta || !it.isBeta }
                .filter { it.versionCode > installedCode }
                .maxByOrNull { it.versionCode }
        }

    private fun parse(json: String): List<AppUpdate> {
        val array = JSONArray(json)
        val result = mutableListOf<AppUpdate>()
        for (i in 0 until array.length()) {
            val release = array.getJSONObject(i)
            if (release.optBoolean("draft")) continue
            val assets = release.optJSONArray("assets") ?: continue
            for (j in 0 until assets.length()) {
                val asset = assets.getJSONObject(j)
                val name = asset.optString("name")
                val match = APK_NAME.matchEntire(name) ?: continue
                // A debug APK is signed with a different key and could never install over a release.
                if (match.groupValues[3].isNotEmpty()) continue
                result += AppUpdate(
                    versionName = match.groupValues[1],
                    versionCode = match.groupValues[2].toLong(),
                    isBeta = release.optBoolean("prerelease"),
                    notes = cleanNotes(release.optString("body")),
                    apkUrl = asset.getString("browser_download_url"),
                    apkName = name,
                    sizeBytes = asset.optLong("size"),
                    sha256 = asset.optString("digest").takeIf { it.startsWith("sha256:") }
                        ?.removePrefix("sha256:")?.lowercase(),
                    pageUrl = release.optString("html_url"),
                )
                break
            }
        }
        return result
    }

    /** Strip the Markdown the release notes are written in, so they read well as plain text. */
    private fun cleanNotes(body: String): String = body
        .replace("\r\n", "\n")
        .trimStart()
        // A top-level title ("# Onecast 2.10.0 — release notes") only repeats the dialog's.
        .let { if (it.startsWith("# ")) it.substringAfter('\n', "") else it }
        .lineSequence()
        .map { line ->
            line.replace(Regex("^#{1,6}\\s*"), "")
                .replace(Regex("^\\s*[-*]\\s+"), "• ")
                .replace("**", "")
                .replace("`", "")
        }
        .joinToString("\n")
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()

    companion object {
        private const val RELEASES_URL =
            "https://api.github.com/repos/minospace/onecast/releases?per_page=30"
        private val APK_NAME = Regex("""Onecast-(?:[a-z]+-)?(\d[^-]*)-(\d+)(-debug)?\.apk""")

        /** The installed app's version code. */
        fun installedVersionCode(context: Context): Long {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
        }
    }
}
