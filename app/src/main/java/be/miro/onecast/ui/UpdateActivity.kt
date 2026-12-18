package be.miro.onecast.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.format.DateUtils
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import be.miro.onecast.R
import be.miro.onecast.appUpdates
import be.miro.onecast.appSettings
import be.miro.onecast.data.AppSettings
import be.miro.onecast.databinding.ActivityUpdateBinding
import be.miro.onecast.update.AppUpdate
import be.miro.onecast.update.UpdateChecker
import be.miro.onecast.update.UpdateInstaller
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Software update: the installed version, whether a newer one is out (and what's new in it), a
 * single button that checks or installs, and the update options. Reached from Settings → About and
 * from the snackbar the daily check shows on Home.
 *
 * What the last check found lives in [be.miro.onecast.update.AppUpdates.available], and a running
 * download in the installer's status, so the screen shows the same thing when it's reopened.
 */
class UpdateActivity : AppCompatActivity() {

    private lateinit var binding: ActivityUpdateBinding
    private val updatePrompt = UpdatePrompt(this)

    private var amoledApplied = false
    private var themeApplied = 0

    private var checkJob: Job? = null
    /** Set when the last check the user started here couldn't reach GitHub. */
    private var checkFailed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ExpressiveTheme.apply(this)
        binding = ActivityUpdateBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.toolbarLayout.setNavigationButtonAsBack()
        amoledApplied = AmoledTheme.isActive(this)
        themeApplied = ExpressiveTheme.signature(this)

        GroupedListDecoration.applySingleRow(binding.statusCard)
        GroupedListDecoration.applySingleRow(binding.notesCard)
        GroupedListDecoration.applyGroup(
            listOf(binding.autoRow, binding.betaRow),
            listOf(binding.optionsDivider),
        )

        val code = UpdateChecker.installedVersionCode(this)
        val name = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        binding.installedVersion.text = getString(R.string.software_update_version, name, code)
        binding.debugNote.visibility =
            if (appUpdates.installer.canUpdateInPlace()) View.GONE else View.VISIBLE

        bindOptions()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                appUpdates.available.combine(appUpdates.installer.status) { update, status -> update to status }
                    .collect { (update, status) -> render(update, status) }
            }
        }

        // Opening the screen is asking "is there an update?", so answer it unless it was just asked.
        if (savedInstanceState == null &&
            System.currentTimeMillis() - appUpdates.lastCheckedAt > RECHECK_AFTER_MS
        ) {
            check()
        }
    }

    override fun onResume() {
        super.onResume()
        if (AmoledTheme.isActive(this) != amoledApplied ||
            ExpressiveTheme.signature(this) != themeApplied
        ) {
            recreate()
        }
    }

    private fun bindOptions() {
        val prefs = getSharedPreferences(AppSettings.PREFS_NAME, Context.MODE_PRIVATE)
        binding.autoSwitch.isChecked = appSettings.checkUpdatesAutomatically
        binding.betaSwitch.isChecked = appSettings.includeBetaUpdates
        binding.autoRow.setOnClickListener {
            val on = !binding.autoSwitch.isChecked
            binding.autoSwitch.isChecked = on
            prefs.edit().putBoolean(AppSettings.KEY_CHECK_UPDATES, on).apply()
        }
        binding.betaRow.setOnClickListener {
            val on = !binding.betaSwitch.isChecked
            binding.betaSwitch.isChecked = on
            prefs.edit().putBoolean(AppSettings.KEY_BETA_UPDATES, on).apply()
            // Betas change which versions count, so what was found before may no longer apply.
            if (appUpdates.installer.status.value is UpdateInstaller.Status.Idle) {
                appUpdates.forgetAvailable()
                check()
            }
        }
    }

    private fun check() {
        if (checkJob?.isActive == true) return
        if (appUpdates.installer.status.value !is UpdateInstaller.Status.Idle) return
        checkFailed = false
        checkJob = lifecycleScope.launch {
            render(appUpdates.available.value, appUpdates.installer.status.value)
            try {
                appUpdates.check()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                checkFailed = true
            }
        }
        checkJob?.invokeOnCompletion {
            if (!isDestroyed) render(appUpdates.available.value, appUpdates.installer.status.value)
        }
    }

    private fun render(update: AppUpdate?, status: UpdateInstaller.Status) {
        val checking = checkJob?.isActive == true
        val downloading = status as? UpdateInstaller.Status.Downloading
        val shown = downloading?.update ?: update

        binding.checkingProgress.visibility = if (checking) View.VISIBLE else View.GONE
        binding.statusIcon.visibility = if (checking) View.INVISIBLE else View.VISIBLE
        binding.statusIcon.setImageResource(
            if (shown != null) R.drawable.ic_download else R.drawable.ic_check_circle,
        )
        // Nothing to confirm before the first answer, or when there wasn't one.
        if (shown == null && (checkFailed || appUpdates.lastCheckedAt == 0L)) {
            binding.statusIcon.setImageResource(R.drawable.ic_refresh)
        }

        binding.statusText.text = when {
            downloading != null -> getString(
                R.string.software_update_downloading,
                updatePrompt.versionLabel(downloading.update),
                downloading.percent ?: 0,
            )
            checking -> getString(R.string.software_update_checking)
            checkFailed && update == null -> getString(R.string.software_update_failed_title)
            update != null -> getString(R.string.software_update_available, updatePrompt.versionLabel(update))
            appUpdates.lastCheckedAt == 0L -> getString(R.string.software_update_not_checked)
            else -> getString(R.string.software_update_up_to_date)
        }
        binding.statusDetail.text = when {
            checkFailed && !checking && update == null -> getString(R.string.software_update_failed)
            else -> lastCheckedLabel()
        }

        binding.downloadProgress.visibility = if (downloading != null) View.VISIBLE else View.GONE
        binding.downloadProgress.progress = downloading?.percent ?: 0

        binding.primaryAction.apply {
            text = getString(if (update != null) R.string.software_update_install else R.string.software_update_check)
            visibility = if (downloading != null) View.GONE else View.VISIBLE
            isEnabled = !checking
            alpha = if (checking) 0.5f else 1f
            setOnClickListener {
                val target = appUpdates.available.value
                if (target != null) updatePrompt.install(target) else check()
            }
        }

        binding.notesCard.visibility = if (shown != null) View.VISIBLE else View.GONE
        if (shown != null) {
            binding.notesTitle.text = getString(R.string.software_update_whats_new, updatePrompt.versionLabel(shown))
            val size = Format.fileSize(shown.sizeBytes)
            binding.notesSize.text = getString(
                if (shown.isBeta) R.string.software_update_size_beta else R.string.software_update_size,
                size,
            )
            binding.notesBody.text = shown.notes.ifBlank { getString(R.string.software_update_no_notes) }
            binding.notesOpenGithub.setOnClickListener { updatePrompt.openPage(shown) }
        }
    }

    private fun lastCheckedLabel(): String {
        val at = appUpdates.lastCheckedAt
        if (at == 0L) return getString(R.string.software_update_never_checked)
        val now = System.currentTimeMillis()
        val label = if (now - at < DateUtils.MINUTE_IN_MILLIS) {
            getString(R.string.software_update_just_now)
        } else {
            DateUtils.getRelativeTimeSpanString(at, now, DateUtils.MINUTE_IN_MILLIS).toString()
                .replaceFirstChar { it.lowercase() }
        }
        return getString(R.string.software_update_last_checked, label)
    }

    companion object {
        /** Opening the screen checks again once the last answer is older than this. */
        private const val RECHECK_AFTER_MS = 15L * 60 * 1000

        fun open(context: Context) {
            context.startActivity(Intent(context, UpdateActivity::class.java))
        }
    }
}
