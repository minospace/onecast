package be.miro.onecast.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import be.miro.onecast.R
import be.miro.onecast.appUpdates
import be.miro.onecast.update.AppUpdate
import com.google.android.material.snackbar.Snackbar

/**
 * The screens' side of updating from GitHub: starting an install (with the one-time trip to
 * Android's "Install unknown apps" setting), and the snackbar the daily check shows, which leads to
 * the Software update screen ([UpdateActivity]).
 *
 * Create it as a property of the activity (it registers an activity-result callback, which must
 * happen before the activity starts).
 */
class UpdatePrompt(private val activity: AppCompatActivity) {

    /** The update waiting on the user to allow installs, resumed when they come back. */
    private var waitingForPermission: AppUpdate? = null

    private val unknownSources =
        activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            val update = waitingForPermission ?: return@registerForActivityResult
            waitingForPermission = null
            if (activity.appUpdates.installer.canRequestInstalls()) {
                download(update)
            } else {
                showMessage(activity, R.string.update_permission_denied, long = true)
            }
        }

    /** Let the user know (once per version) that the daily check found [update]. */
    fun announce(root: View, anchor: View?, update: AppUpdate) {
        val bar = Snackbar.make(
            root,
            activity.getString(R.string.update_available, versionLabel(update)),
            ANNOUNCE_DURATION_MS,
        ).setAction(R.string.update_view) { UpdateActivity.open(activity) }
        if (anchor != null && anchor.isShown && anchor.height > 0) bar.anchorView = anchor
        bar.showStyled()
    }

    /**
     * Download and install [update], first clearing what stands in the way: a debug build that
     * can't take a release, Android 6 (no in-app install) or the "Install unknown apps" permission.
     */
    fun install(update: AppUpdate) {
        val installer = activity.appUpdates.installer
        when {
            !installer.canUpdateInPlace() -> DialogBuilder(activity)
                .setTitle(R.string.update_debug_title)
                .setMessage(R.string.update_debug_message)
                .setPositiveButton(R.string.update_open_github) { _, _ -> openPage(update) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()

            !installer.supportsInAppInstall() -> openPage(update)

            !installer.canRequestInstalls() -> DialogBuilder(activity)
                .setTitle(R.string.update_permission_title)
                .setMessage(R.string.update_permission_message)
                .setPositiveButton(R.string.update_permission_confirm) { _, _ -> requestPermission(update) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()

            else -> download(update)
        }
    }

    private fun requestPermission(update: AppUpdate) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return download(update)
        waitingForPermission = update
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${activity.packageName}"),
        )
        try {
            unknownSources.launch(intent)
        } catch (_: ActivityNotFoundException) {
            waitingForPermission = null
            openPage(update)
        }
    }

    private fun download(update: AppUpdate) {
        activity.appUpdates.installer.start(update)
        showMessage(activity, activity.getString(R.string.update_downloading, versionLabel(update)))
    }

    fun openPage(update: AppUpdate) {
        runCatching {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(update.pageUrl)))
        }
    }

    fun versionLabel(update: AppUpdate): String =
        if (update.isBeta) {
            activity.getString(R.string.update_version_beta, update.versionName)
        } else {
            update.versionName
        }

    private companion object {
        const val ANNOUNCE_DURATION_MS = 8000
    }
}
