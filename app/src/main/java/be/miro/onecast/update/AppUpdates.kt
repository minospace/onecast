package be.miro.onecast.update

import android.content.Context
import be.miro.onecast.data.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient

/**
 * Updating the app from its GitHub releases: the [checker] that finds a newer build, the
 * [installer] that fetches and installs it, and the bookkeeping for the once-a-day check.
 *
 * That bookkeeping lives in its own prefs file, not [AppSettings.PREFS_NAME]: backups copy the
 * settings file whole, and "when did this phone last check" doesn't belong in one.
 */
class AppUpdates(
    private val context: Context,
    private val settings: AppSettings,
    scope: CoroutineScope,
) {
    private val client = OkHttpClient()

    val checker = UpdateChecker(client)
    val installer = UpdateInstaller(context, client, scope)

    private val state = context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)

    private val _available = MutableStateFlow<AppUpdate?>(null)

    /**
     * The newer version the last successful check found (null if none, or nothing checked yet in
     * this process), so the Software update screen and Settings can show it without asking again.
     */
    val available: StateFlow<AppUpdate?> = _available.asStateFlow()

    /** When GitHub last answered a check (manual or daily), or 0 if it never has. */
    val lastCheckedAt: Long
        get() = state.getLong(KEY_LAST_SUCCESS, 0L)

    /** A check the user asked for. Throws [UpdateChecker.CheckFailedException] when it can't. */
    suspend fun check(): AppUpdate? {
        val update = checker.findUpdate(UpdateChecker.installedVersionCode(context), settings.includeBetaUpdates)
        state.edit().putLong(KEY_LAST_SUCCESS, System.currentTimeMillis()).apply()
        _available.value = update
        return update
    }

    /** Forget what the last check found, e.g. after the beta setting changed what counts. */
    fun forgetAvailable() {
        _available.value = null
    }

    /**
     * The daily background check: returns an update only the first time it's found, so the user
     * is told about each version once. Quietly returns null when it isn't time yet, the user turned
     * it off, or GitHub can't be reached.
     */
    suspend fun dailyCheck(): AppUpdate? {
        if (!settings.checkUpdatesAutomatically) return null
        if (installer.status.value !is UpdateInstaller.Status.Idle) return null
        val now = System.currentTimeMillis()
        val last = state.getLong(KEY_LAST_CHECK, 0L)
        if (now - last in 0 until CHECK_INTERVAL_MS) return null
        state.edit().putLong(KEY_LAST_CHECK, now).apply()
        val update = try {
            check()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return null
        if (state.getLong(KEY_ANNOUNCED_CODE, -1L) == update.versionCode) return null
        state.edit().putLong(KEY_ANNOUNCED_CODE, update.versionCode).apply()
        return update
    }

    private companion object {
        const val STATE_PREFS = "app_updates"
        const val KEY_LAST_CHECK = "last_check_ms"
        const val KEY_LAST_SUCCESS = "last_success_ms"
        const val KEY_ANNOUNCED_CODE = "announced_version_code"
        const val CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000
    }
}
