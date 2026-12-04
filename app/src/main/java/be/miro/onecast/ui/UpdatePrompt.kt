package be.miro.onecast.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import be.miro.onecast.R
import be.miro.onecast.appUpdates
import be.miro.onecast.update.AppUpdate
import com.google.android.material.snackbar.Snackbar

/**
 * The screens' side of updating from GitHub: the "update to …?" dialog, the one-time trip to
 * Android's "Install unknown apps" setting, and the snackbar the daily check shows.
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
                Toast.makeText(activity, R.string.update_permission_denied, Toast.LENGTH_LONG).show()
            }
        }

    /** Ask whether to install [update], showing what's new in it. */
    fun show(update: AppUpdate) {
        val version = versionLabel(update)
        val message = buildString {
            append(activity.getString(R.string.update_dialog_message, Format.fileSize(update.sizeBytes)))
            if (update.notes.isNotBlank()) {
                append("\n\n")
                append(update.notes)
            }
        }
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.update_dialog_title, version))
            .setMessage(message)
            .setPositiveButton(R.string.update_dialog_confirm) { _, _ -> proceed(update) }
            .setNegativeButton(R.string.update_dialog_later, null)
            .show()
    }

    /** Let the user know (once per version) that the daily check found [update]. */
    fun announce(root: View, anchor: View?, update: AppUpdate) {
        val bar = Snackbar.make(
            root,
            activity.getString(R.string.update_available, versionLabel(update)),
            ANNOUNCE_DURATION_MS,
        ).setAction(R.string.update_view) { show(update) }
        if (anchor != null && anchor.isShown && anchor.height > 0) bar.anchorView = anchor
        bar.show()
    }

    private fun proceed(update: AppUpdate) {
        val installer = activity.appUpdates.installer
        when {
            !installer.canUpdateInPlace() -> AlertDialog.Builder(activity)
                .setTitle(R.string.update_debug_title)
                .setMessage(R.string.update_debug_message)
                .setPositiveButton(R.string.update_open_github) { _, _ -> openPage(update) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()

            !installer.supportsInAppInstall() -> openPage(update)

            !installer.canRequestInstalls() -> AlertDialog.Builder(activity)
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
        Toast.makeText(
            activity,
            activity.getString(R.string.update_downloading, versionLabel(update)),
            Toast.LENGTH_SHORT,
        ).show()
    }

    private fun openPage(update: AppUpdate) {
        runCatching {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(update.pageUrl)))
        }
    }

    private fun versionLabel(update: AppUpdate): String =
        if (update.isBeta) {
            activity.getString(R.string.update_version_beta, update.versionName)
        } else {
            update.versionName
        }

    private companion object {
        const val ANNOUNCE_DURATION_MS = 8000
    }
}
