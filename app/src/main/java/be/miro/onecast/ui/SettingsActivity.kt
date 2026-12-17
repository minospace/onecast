package be.miro.onecast.ui

import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.util.SeslRoundedCorner
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroupAdapter
import androidx.recyclerview.widget.RecyclerView
import be.miro.onecast.OnecastApp
import be.miro.onecast.R
import be.miro.onecast.appUpdates
import be.miro.onecast.backups
import be.miro.onecast.data.AppSettings
import be.miro.onecast.data.BackupManager
import be.miro.onecast.data.OpmlManager
import be.miro.onecast.opml
import be.miro.onecast.databinding.ActivitySettingsBinding
import be.miro.onecast.podcastRepository
import be.miro.onecast.update.UpdateInstaller
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** App settings: each preference category is a rounded surface group on the page. */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private var amoledApplied = false

    /** Registered up front: it waits on the "Install unknown apps" screen to come back. */
    val updatePrompt = UpdatePrompt(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Must precede inflation — the accent overlay only reaches views inflated after it.
        ExpressiveTheme.apply(this)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.toolbarLayout.setNavigationButtonAsBack()

        amoledApplied = AmoledTheme.isActive(this)

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.settings_container, SettingsFragment())
                .commit()
        }
    }

    override fun onResume() {
        super.onResume()
        if (AmoledTheme.isActive(this) != amoledApplied) recreate()
    }

    class SettingsFragment : PreferenceFragmentCompat() {

        private val exportBackup = registerForActivityResult(
            object : ActivityResultContracts.CreateDocument() {
                // This activity version has no MIME-type constructor; set it on the intent instead.
                override fun createIntent(context: android.content.Context, input: String) =
                    super.createIntent(context, input).setType(BACKUP_MIME)
            },
        ) { uri -> uri?.let(::runExport) }

        private val importBackup = registerForActivityResult(
            ActivityResultContracts.OpenDocument(),
        ) { uri -> uri?.let(::confirmImport) }

        private val exportOpml = registerForActivityResult(
            object : ActivityResultContracts.CreateDocument() {
                override fun createIntent(context: android.content.Context, input: String) =
                    super.createIntent(context, input).setType(OPML_MIME)
            },
        ) { uri -> uri?.let(::runOpmlExport) }

        private val importOpml = registerForActivityResult(
            ActivityResultContracts.OpenDocument(),
        ) { uri -> uri?.let(::runOpmlImport) }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            // Write into the same prefs file AppSettings reads, so changes reach playback directly.
            preferenceManager.sharedPreferencesName = AppSettings.PREFS_NAME
            setPreferencesFromResource(R.xml.settings, rootKey)

            (findPreference<MultiSelectListPreference>(AppSettings.KEY_PLAYBACK_SPEEDS))?.let { pref ->
                updateSpeedsSummary(pref, pref.values)
                pref.setOnPreferenceChangeListener { _, newValue ->
                    @Suppress("UNCHECKED_CAST")
                    updateSpeedsSummary(pref, newValue as? Set<String> ?: emptySet())
                    true
                }
            }

            // Toggling pure-black re-themes the whole app; rebuild this screen for instant feedback.
            findPreference<Preference>(AppSettings.KEY_AMOLED_BLACK)?.setOnPreferenceChangeListener { _, _ ->
                view?.post { activity?.recreate() }
                true
            }

            // The accent overlay is layered on in onCreate, so it only reaches a freshly inflated
            // screen; rebuild so this one recolours under the user straight away.
            findPreference<Preference>(AppSettings.KEY_EXPRESSIVE_COLOR)?.setOnPreferenceChangeListener { _, _ ->
                view?.post { activity?.recreate() }
                true
            }

            // The Material 3 theme already includes the Material You accent, so that switch would do
            // nothing while it's on: hide it rather than leave a dead control.
            findPreference<Preference>(AppSettings.KEY_EXPRESSIVE_COLOR)?.isVisible =
                !ExpressiveTheme.isMaterial3(requireContext())
            findPreference<Preference>(AppSettings.KEY_MATERIAL3_THEME)?.setOnPreferenceChangeListener { _, _ ->
                view?.post { activity?.recreate() }
                true
            }

            findPreference<Preference>(KEY_APP_VERSION)?.summary = versionSummary()

            findPreference<Preference>(KEY_UPDATE_CHECK)?.setOnPreferenceClickListener {
                checkForUpdate()
                true
            }

            findPreference<Preference>(KEY_BACKUP_EXPORT)?.setOnPreferenceClickListener {
                val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
                exportBackup.launch("onecast-backup-$date.json")
                true
            }
            findPreference<Preference>(KEY_OPML_EXPORT)?.setOnPreferenceClickListener {
                exportOpml.launch("onecast-subscriptions.opml")
                true
            }
            findPreference<Preference>(KEY_OPML_IMPORT)?.setOnPreferenceClickListener {
                // OPML files come tagged every which way (or as nothing at all), so take any file.
                importOpml.launch(arrayOf(OPML_MIME, "text/xml", "application/xml", "application/octet-stream", "text/*", "*/*"))
                true
            }
            findPreference<Preference>(KEY_BACKUP_IMPORT)?.setOnPreferenceClickListener {
                // Some file pickers don't tag .json as application/json, so offer generic files too.
                importBackup.launch(arrayOf(BACKUP_MIME, "application/octet-stream", "text/*"))
                true
            }
        }

        private var checkingForUpdate = false

        private fun checkForUpdate() {
            if (checkingForUpdate) return
            if (requireContext().appUpdates.installer.status.value !is UpdateInstaller.Status.Idle) return
            checkingForUpdate = true
            renderUpdateRow(UpdateInstaller.Status.Idle)
            // The fragment's scope: a check is quick, and its answer is only useful on this screen.
            lifecycleScope.launch {
                val result = try {
                    Result.success(requireContext().appUpdates.check())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                } finally {
                    checkingForUpdate = false
                }
                renderUpdateRow(currentUpdateStatus())
                val update = result.getOrElse {
                    Toast.makeText(requireContext(), R.string.update_check_failed, Toast.LENGTH_LONG).show()
                    return@launch
                }
                if (update == null) {
                    Toast.makeText(requireContext(), R.string.update_up_to_date, Toast.LENGTH_SHORT).show()
                } else {
                    (activity as? SettingsActivity)?.updatePrompt?.show(update)
                }
            }
        }

        private fun currentUpdateStatus() = requireContext().appUpdates.installer.status.value

        /** The "Check for updates" row doubles as the download's progress while one is running. */
        private fun renderUpdateRow(status: UpdateInstaller.Status) {
            val pref = findPreference<Preference>(KEY_UPDATE_CHECK) ?: return
            pref.summary = when {
                status is UpdateInstaller.Status.Downloading -> status.percent
                    ?.let { getString(R.string.settings_update_downloading, it) }
                    ?: getString(R.string.settings_update_downloading_indeterminate)
                checkingForUpdate -> getString(R.string.settings_update_checking)
                else -> getString(R.string.settings_update_check_summary)
            }
        }

        // Backup work runs in the app scope so leaving Settings mid-way doesn't cut it short.

        private fun runExport(uri: Uri) {
            val app = requireContext().applicationContext as OnecastApp
            app.appScope.launch {
                val message = try {
                    app.backups.export(app.contentResolver, uri)
                    app.getString(R.string.backup_exported)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    app.getString(R.string.backup_export_failed)
                }
                Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
            }
        }

        private fun confirmImport(uri: Uri) {
            DialogBuilder(requireContext())
                .setTitle(R.string.backup_import_confirm_title)
                .setMessage(R.string.backup_import_confirm_message)
                .setPositiveButton(R.string.backup_import_confirm) { _, _ -> runImport(uri) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        private fun runImport(uri: Uri) {
            val app = requireContext().applicationContext as OnecastApp
            app.appScope.launch {
                val message = try {
                    val result = app.backups.import(app.contentResolver, uri)
                    // Restored settings may change the theme, and the summaries above show old values.
                    activity?.recreate()
                    // Newly added podcasts were stored as stale, so this fetches their full feeds.
                    app.appScope.launch { app.podcastRepository.refreshStalePodcasts() }
                    app.resources.getQuantityString(
                        R.plurals.backup_imported,
                        result.podcastsTotal,
                        result.podcastsTotal,
                        result.podcastsAdded,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: BackupManager.InvalidBackupException) {
                    app.getString(R.string.backup_import_failed)
                } catch (_: Exception) {
                    app.getString(R.string.backup_import_read_failed)
                }
                Toast.makeText(app, message, Toast.LENGTH_LONG).show()
            }
        }

        private fun runOpmlExport(uri: Uri) {
            val app = requireContext().applicationContext as OnecastApp
            app.appScope.launch {
                val message = try {
                    app.opml.export(app.contentResolver, uri)
                    app.getString(R.string.opml_exported)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    app.getString(R.string.opml_export_failed)
                }
                Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
            }
        }

        /** No confirmation: an OPML import only ever adds subscriptions, never changes or removes. */
        private fun runOpmlImport(uri: Uri) {
            val app = requireContext().applicationContext as OnecastApp
            app.appScope.launch {
                val message = try {
                    val result = app.opml.import(app.contentResolver, uri)
                    when {
                        result.found == 0 -> app.getString(R.string.opml_import_empty)
                        result.added == 0 -> app.getString(R.string.opml_imported_none)
                        else -> {
                            // Added stale, so this fetches each new podcast's episodes.
                            app.appScope.launch { app.podcastRepository.refreshStalePodcasts() }
                            app.resources.getQuantityString(R.plurals.opml_imported, result.added, result.added)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: OpmlManager.InvalidOpmlException) {
                    app.getString(R.string.opml_import_failed)
                } catch (_: Exception) {
                    app.getString(R.string.opml_import_read_failed)
                }
                Toast.makeText(app, message, Toast.LENGTH_LONG).show()
            }
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)
            when {
                Material3.isActive(requireContext()) -> segmentForMaterial3()
                AmoledTheme.isActive(requireContext()) -> flattenForAmoled()
                else -> applyCardStyle()
            }
            viewLifecycleOwner.lifecycleScope.launch {
                viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    requireContext().appUpdates.installer.status.collect(::renderUpdateRow)
                }
            }
        }

        /**
         * Give each [androidx.preference.PreferenceCategory] the design system's list-group look: a
         * rounded `surface` card on the page, its section label sitting in the gap above it, inset
         * by the 12dp screen gutter. The SESL framework already draws this shape, but paints its
         * corners from the page-coloured `sesl_round_and_bgcolor_*`, so the colours are set here:
         *  - the RecyclerView background paints the card body behind the rows,
         *  - the fill below the last item is the window colour so the card ends and the surface
         *    shows through underneath,
         *  - the private rounded-corner painters are recoloured to the card so the corners match the
         *    body instead of vanishing (their colour is baked in from the flattened resource),
         *  - the category subheaders are painted the window colour so they read as gaps between cards.
         */
        private fun applyCardStyle() {
            val card = AmoledTheme.surface(requireContext())
            val window = DesignTokens.page(requireContext())
            seslSetRoundedCorner(true)
            listView.setBackgroundColor(card)
            listView.seslSetFillBottomEnabled(true)
            listView.seslSetFillBottomColor(window)
            // `mRoundedCorner` rounds each PreferenceCategory item group (the visible cards), so it
            // must match the card body. `mListRoundedCorner` rounds the RecyclerView's *outer*
            // bounds — but the list's top is a gap (the first section label sits above the first
            // card), so painting those outer corners the card colour draws stray card-coloured arcs
            // in the gap above the first section. Paint them the window colour so they vanish into
            // the background instead.
            recolorRoundedCorner("mRoundedCorner", card)
            recolorRoundedCorner("mListRoundedCorner", window)
            recolorRoundedCorner("mSubheaderRoundedCorner", window)
            // The last card's bottom corners are rounded by the RecyclerView's *own* painter (used
            // with the fill-bottom fill), not the PreferenceFragment's. Its colour is baked in from
            // the theme's roundedCornerColor at construction and `seslSetFillBottomColor` doesn't
            // touch it, so it could disagree with the page colour under the last card. Repaint it the
            // window colour so the last card rounds off cleanly into the background.
            recolorListViewRoundedCorner(window)
            paintSubheaders(window)
            setCardSideMargins(resources.getDimensionPixelSize(R.dimen.settings_card_horizontal_margin))
        }

        /**
         * Material 3 theme: the M3 Expressive settings list — every preference its own rounded
         * card in a segmented group (the app's [GroupedListDecoration], grouped by category), no
         * hairlines, and category labels in the accent. SESL's own cards are switched off first.
         */
        private fun segmentForMaterial3() {
            seslSetRoundedCorner(false)
            listView.seslSetFillBottomEnabled(false)
            setDivider(null)
            setCardSideMargins(0)
            val gutter = resources.getDimensionPixelSize(R.dimen.gutter)
            listView.setPadding(gutter, listView.paddingTop, gutter, listView.paddingBottom)
            listView.clipToPadding = false
            listView.addItemDecoration(
                GroupedListDecoration(requireContext(), dividerStartInset = 0) { position ->
                    val pref = (listView.adapter as? PreferenceGroupAdapter)?.getItem(position)
                    if (pref == null || pref is PreferenceCategory) null else pref.parent
                },
            )
            val accent = ExpressiveTheme.accentText(requireContext())
            forEachSubheader { header ->
                header.background = null
                header.findViewById<TextView>(android.R.id.title)?.setTextColor(accent)
            }
        }

        /** Pure-black mode: the cards turn black, so drop them and let the list sit flat on the page. */
        private fun flattenForAmoled() {
            seslSetRoundedCorner(false)
            listView.seslSetFillBottomEnabled(false)
            paintSubheaders(null)
            setCardSideMargins(0)
        }

        /** Inset the RecyclerView itself (not just its content) so the card floats with a gap. */
        private fun setCardSideMargins(marginPx: Int) {
            listView.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                marginStart = marginPx
                marginEnd = marginPx
            }
        }

        /**
         * Recolour one of [PreferenceFragmentCompat]'s private `SeslRoundedCorner` painters. Their
         * colour is fixed at construction from `sesl_round_and_bgcolor` (globally flattened to the
         * window background in this app), and there's no public setter, so reflect the field and
         * repaint it. SESL versions are pinned in the build, so the field names are stable.
         */
        private fun recolorRoundedCorner(fieldName: String, color: Int) {
            runCatching {
                val field = PreferenceFragmentCompat::class.java.getDeclaredField(fieldName)
                field.isAccessible = true
                (field.get(this) as? SeslRoundedCorner)
                    ?.setRoundedCornerColor(SeslRoundedCorner.ROUNDED_CORNER_ALL, color)
            }
        }

        /**
         * Recolour the SESL [RecyclerView]'s own last-corner painter (a private `mRoundedCorner`
         * used to round the last item over the fill-bottom fill). Like the fragment's painters its
         * colour is baked in at construction with no public setter, so reflect and repaint it.
         */
        private fun recolorListViewRoundedCorner(color: Int) {
            runCatching {
                val field = RecyclerView::class.java.getDeclaredField("mRoundedCorner")
                field.isAccessible = true
                (field.get(listView) as? SeslRoundedCorner)
                    ?.setRoundedCornerColor(SeslRoundedCorner.ROUNDED_CORNER_ALL, color)
            }
        }

        /**
         * Paint every category subheader [color] (or clear it with `null`), now and as rows recycle.
         * A category header tags its view "preferencecategory"; in card mode the window colour makes
         * it a gap between cards, in pure-black mode a null background flattens it onto the page.
         */
        private fun paintSubheaders(color: Int?) = forEachSubheader { view ->
            if (color == null) view.background = null else view.setBackgroundColor(color)
        }

        /** Run [action] on every category subheader, now and as rows recycle. */
        private fun forEachSubheader(action: (View) -> Unit) {
            fun apply(view: View) {
                if (view.tag == "preferencecategory") action(view)
            }
            for (i in 0 until listView.childCount) apply(listView.getChildAt(i))
            listView.addOnChildAttachStateChangeListener(
                object : RecyclerView.OnChildAttachStateChangeListener {
                    override fun onChildViewAttachedToWindow(child: View) = apply(child)
                    override fun onChildViewDetachedFromWindow(child: View) = Unit
                },
            )
        }

        /** "2.10.0 (build 43)" — the release name plus the install's version code. */
        private fun versionSummary(): String {
            val context = requireContext()
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            return getString(R.string.settings_version_summary, info.versionName, code)
        }

        /** Summarise the enabled speeds as a sorted, comma-separated list (e.g. "0.8×, 1.0×, 1.5×"). */
        private fun updateSpeedsSummary(pref: MultiSelectListPreference, values: Set<String>) {
            pref.summary = values.mapNotNull { it.toFloatOrNull() }
                .sorted()
                .joinToString(", ") { "${it}×" }
                .ifEmpty { getString(R.string.settings_speeds_empty) }
        }

        private companion object {
            const val KEY_APP_VERSION = "app_version"
            const val KEY_UPDATE_CHECK = "update_check"
            const val KEY_BACKUP_EXPORT = "backup_export"
            const val KEY_BACKUP_IMPORT = "backup_import"
            const val BACKUP_MIME = "application/json"
            const val KEY_OPML_EXPORT = "opml_export"
            const val KEY_OPML_IMPORT = "opml_import"
            const val OPML_MIME = "text/x-opml"
        }
    }
}
