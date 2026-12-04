package be.miro.onecast.update

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.FileProvider
import be.miro.onecast.R
import be.miro.onecast.ui.Format
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Downloads an [AppUpdate]'s APK, checks it, and hands it to Android's package installer — which
 * always asks the user to confirm; a sideloaded app can't (and shouldn't) skip that.
 *
 * Before the installer sees the file, it must match GitHub's SHA-256 and be signed with the same
 * key as the installed app. Android refuses an update signed with another key anyway, but only
 * after the user confirmed, with a vague "App not installed"; checking first lets us say why.
 *
 * The APK lives in `cache/updates/` (exposed through the app's FileProvider), and is removed once
 * the update is installed, see [cleanUp].
 */
class UpdateInstaller(
    private val context: Context,
    private val client: OkHttpClient,
    private val scope: CoroutineScope,
) {

    sealed interface Status {
        data object Idle : Status
        /** [percent] is null while the size is still unknown. */
        data class Downloading(val update: AppUpdate, val percent: Int?) : Status
    }

    private val _status = MutableStateFlow<Status>(Status.Idle)
    val status: StateFlow<Status> = _status.asStateFlow()

    private var job: Job? = null

    private val dir get() = File(context.cacheDir, "updates")

    /** Whether Android will let this app open the package installer at all. */
    fun canRequestInstalls(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()

    /**
     * Whether an update can be installed over this build. A debug build is signed with the
     * development key, which no GitHub release is, so Android would refuse it.
     */
    fun canUpdateInPlace(): Boolean =
        context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0

    /**
     * The package installer only takes a `content://` APK from Android 7; on 6 the release page is
     * opened instead, where the browser downloads it.
     */
    fun supportsInAppInstall(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N

    /** Start downloading [update] unless a download is already running. */
    fun start(update: AppUpdate) {
        if (job?.isActive == true) return
        _status.value = Status.Downloading(update, null)
        job = scope.launch {
            try {
                val apk = download(update)
                verify(update, apk)
                notifyReady(update, apk)
                // Opens the installer straight away while the app is in front; from the background
                // Android blocks it, and the "ready" notification above is the way in.
                runCatching { context.startActivity(installIntent(apk)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = (e as? UpdateFailedException)?.message
                    ?: context.getString(R.string.update_failed_network)
                // The notification holds the whole reason, and still reaches the user if they've
                // left the app; the toast is the quick word while they're in it.
                val text = context.getString(R.string.update_failed, reason)
                if (notifyFailed(update, text)) {
                    Toast.makeText(context, R.string.update_failed_short, Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, text, Toast.LENGTH_LONG).show()
                }
            } finally {
                _status.value = Status.Idle
            }
        }
    }

    /**
     * Drop APKs that are installed now (or older), and the notification that offered them. Called
     * once per process, which is how the leftovers of an update that just went in are cleared.
     */
    fun cleanUp() {
        scope.launch(Dispatchers.IO) {
            if (job?.isActive == true) return@launch
            val installed = UpdateChecker.installedVersionCode(context)
            val files = dir.listFiles().orEmpty()
            val stale = files.filter { file ->
                val code = CODE_IN_NAME.find(file.name)?.groupValues?.get(1)?.toLongOrNull()
                file.name.endsWith(".part") || code == null || code <= installed
            }
            stale.forEach { it.delete() }
            if (stale.size == files.size) cancelNotification()
        }
    }

    private suspend fun download(update: AppUpdate): File = withContext(Dispatchers.IO) {
        dir.mkdirs()
        val target = File(dir, "Onecast-${update.versionCode}.apk")
        val part = File(dir, "${target.name}.part")
        part.delete()
        val request = Request.Builder().url(update.apkUrl).build()
        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw UpdateFailedException(context.getString(R.string.update_failed_http, response.code))
                }
                val body = response.body ?: throw UpdateFailedException(context.getString(R.string.update_failed_network))
                val total = body.contentLength().takeIf { it > 0 } ?: update.sizeBytes
                var done = 0L
                var lastPercent = -1
                var lastPostedAt = 0L
                showProgress(update, null)
                body.byteStream().use { input ->
                    part.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            done += read
                            val percent = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else null
                            if (percent != null && percent != lastPercent) {
                                lastPercent = percent
                                _status.value = Status.Downloading(update, percent)
                                // Android drops a package's notification updates past a few a
                                // second, and the dropped one may be the "ready"/"failed" that
                                // follows, so the bar only moves twice a second.
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastPostedAt >= PROGRESS_INTERVAL_MS) {
                                    lastPostedAt = now
                                    showProgress(update, percent)
                                }
                            }
                        }
                    }
                }
                if (total > 0 && done != total) {
                    throw UpdateFailedException(context.getString(R.string.update_failed_truncated))
                }
            }
            target.delete()
            if (!part.renameTo(target)) throw IOException("Couldn't save the update")
            target
        } catch (e: Exception) {
            part.delete()
            throw e
        }
    }

    private suspend fun verify(update: AppUpdate, apk: File) = withContext(Dispatchers.IO) {
        update.sha256?.let { expected ->
            if (sha256(apk) != expected) {
                apk.delete()
                throw UpdateFailedException(context.getString(R.string.update_failed_corrupt))
            }
        }
        if (!sameSigner(apk)) {
            apk.delete()
            throw UpdateFailedException(context.getString(R.string.update_failed_signature))
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Whether [apk] is this app, signed by the key the installed app is signed with. When Android
     * can't tell us an archive's signers (some older versions), let the installer decide.
     */
    @SuppressLint("PackageManagerGetSignatures")
    private fun sameSigner(apk: File): Boolean {
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val archive = pm.getPackageArchiveInfo(apk.path, flags) ?: return false
        if (archive.packageName != context.packageName) return false
        val installed = pm.getPackageInfo(context.packageName, flags)
        val archiveSigners = signers(archive)
        val installedSigners = signers(installed)
        if (archiveSigners.isEmpty() || installedSigners.isEmpty()) return true
        return archiveSigners.any { it in installedSigners }
    }

    private fun signers(info: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signing = info.signingInfo ?: return emptySet()
            if (signing.hasMultipleSigners()) signing.apkContentsSigners else signing.signingCertificateHistory
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        }
        return signatures.orEmpty().map { it.toCharsString() }.toSet()
    }

    private fun installIntent(apk: File): Intent {
        val uri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, APK_MIME)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    // ── Notifications ────────────────────────────────────────────────────────────────────────────

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                context.getString(R.string.update_channel),
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
    }

    private fun showProgress(update: AppUpdate, percent: Int?) {
        val builder = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(context.getString(R.string.update_downloading, update.versionName))
            .setContentText(Format.fileSize(update.sizeBytes))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
        if (percent != null) builder.setProgress(100, percent, false) else builder.setProgress(0, 0, true)
        post(builder)
    }

    private fun notifyReady(update: AppUpdate, apk: File) {
        val tap = PendingIntent.getActivity(
            context,
            0,
            installIntent(apk),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(context.getString(R.string.update_ready_title, update.versionName))
            .setContentText(context.getString(R.string.update_ready_text))
            .setContentIntent(tap)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setAutoCancel(true)
        post(builder)
    }

    /** Returns false when notifications are off, so the caller can say it another way. */
    private fun notifyFailed(update: AppUpdate, text: String): Boolean {
        val builder = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(context.getString(R.string.update_failed_title, update.versionName))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
        return post(builder)
    }

    private fun post(builder: NotificationCompat.Builder): Boolean {
        ensureChannel()
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return false
        return runCatching { manager.notify(NOTIFICATION_ID, builder.build()) }.isSuccess
    }

    private fun cancelNotification() {
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
    }

    /** A failure whose message is already a user-facing reason. */
    private class UpdateFailedException(message: String) : IOException(message)

    private companion object {
        const val CHANNEL = "app_updates"
        const val NOTIFICATION_ID = 4501
        const val PROGRESS_INTERVAL_MS = 500L
        const val APK_MIME = "application/vnd.android.package-archive"
        val CODE_IN_NAME = Regex("""Onecast-(\d+)\.apk""")
    }
}
