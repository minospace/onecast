package be.miro.onecast.ui.podcast

import android.Manifest
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.os.bundleOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import be.miro.onecast.R
import be.miro.onecast.appSettings
import be.miro.onecast.data.Podcast
import be.miro.onecast.data.PodcastRepository
import be.miro.onecast.databinding.SheetPodcastSettingsBinding
import be.miro.onecast.podcastRepository
import be.miro.onecast.refresh.EpisodeNotifications
import be.miro.onecast.ui.AmoledTheme
import be.miro.onecast.ui.DesignTokens
import be.miro.onecast.ui.DialogBuilder
import be.miro.onecast.ui.Material3
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.launch

/**
 * A podcast's own settings: new-episode notifications, its speed, how much of a recurring intro and
 * outro to skip, and the reverse Up Next order. Each change is saved as it's made, and the playback service follows the
 * podcast row, so it applies to an episode that's already playing.
 */
class PodcastSettingsSheet : BottomSheetDialogFragment() {

    private var _binding: SheetPodcastSettingsBinding? = null
    private val binding get() = _binding!!

    private val podcastId: Long get() = requireArguments().getLong(ARG_PODCAST_ID)
    private var podcast: Podcast? = null

    private val requestNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { turnOnNotifications() }

    override fun getTheme(): Int = R.style.Onecast_BottomSheetDialog

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        // The activity's context, not the dialog's — see QueueSheet.
        _binding = SheetPodcastSettingsBinding.inflate(inflater.cloneInContext(requireActivity()), container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        // M3 loading indicator, fields and press motion for views inflated after onStart.
        Material3.decorateTree(view)
        if (AmoledTheme.isActive(requireContext())) {
            view.background?.mutate()?.setTint(Color.BLACK)
            dialog?.window?.navigationBarColor = Color.BLACK
        } else {
            dialog?.window?.navigationBarColor = DesignTokens.surfaceRaised(requireContext())
        }
        binding.settingsNotify.setOnClickListener {
            val p = podcast ?: return@setOnClickListener
            when {
                p.notifyNewEpisodes -> save { it.setNotifyNewEpisodes(p.id, false) }
                // Answered without a dialog once the user has said no for good; either way
                // turnOnNotifications looks at what's actually allowed.
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    !EpisodeNotifications.areAllowed(requireContext()) ->
                    requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                else -> turnOnNotifications()
            }
        }
        binding.settingsSpeed.setOnClickListener { pickSpeed() }
        binding.settingsIntro.setOnClickListener { pickSkip(intro = true) }
        binding.settingsOutro.setOnClickListener { pickSkip(intro = false) }
        binding.settingsReverse.setOnClickListener {
            val p = podcast ?: return@setOnClickListener
            save { it.setReverseQueue(p.id, !p.reverseQueue) }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                requireContext().podcastRepository.observePodcast(podcastId).collect { p ->
                    if (p == null) {
                        dismissAllowingStateLoss()
                        return@collect
                    }
                    podcast = p
                    render(p)
                }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun render(p: Podcast) {
        binding.settingsPodcastName.text = p.title
        // A podcast built from the user's own files has no feed that could bring anything new.
        binding.settingsNotify.visibility = if (p.isLocal) View.GONE else View.VISIBLE
        binding.settingsNotifySwitch.isChecked = p.notifyNewEpisodes
        binding.settingsNotifySummary.setText(
            when {
                p.notifyNewEpisodes && !requireContext().appSettings.backgroundRefresh ->
                    R.string.podcast_settings_notify_refresh_off
                p.notifyNewEpisodes && !EpisodeNotifications.areAllowed(requireContext()) ->
                    R.string.podcast_settings_notify_blocked
                else -> R.string.podcast_settings_notify_summary
            },
        )
        binding.settingsSpeedValue.text = if (p.playbackSpeed > 0f) {
            formatSpeed(p.playbackSpeed)
        } else {
            getString(R.string.podcast_settings_speed_default) + " · " +
                getString(R.string.podcast_settings_speed_default_summary)
        }
        binding.settingsIntroValue.text = skipLabel(p.skipIntroSeconds, intro = true)
        binding.settingsOutroValue.text = skipLabel(p.skipOutroSeconds, intro = false)
        binding.settingsReverseSwitch.isChecked = p.reverseQueue
    }

    /** Turns them on, or explains where to allow them first when the system would swallow them. */
    private fun turnOnNotifications() {
        val context = context ?: return
        if (EpisodeNotifications.areAllowed(context)) {
            save { it.setNotifyNewEpisodes(podcastId, true) }
            return
        }
        DialogBuilder(context)
            .setTitle(R.string.new_episodes_blocked_title)
            .setMessage(R.string.new_episodes_blocked_message)
            .setPositiveButton(R.string.new_episodes_blocked_confirm) { _, _ ->
                startActivity(EpisodeNotifications.settingsIntent(context))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun skipLabel(seconds: Int, intro: Boolean): String = when {
        seconds <= 0 -> getString(R.string.podcast_settings_skip_off)
        intro -> getString(R.string.podcast_settings_skip_value, seconds)
        else -> getString(R.string.podcast_settings_outro_value, seconds)
    }

    private fun pickSpeed() {
        val p = podcast ?: return
        val values = resources.getStringArray(R.array.speed_values).mapNotNull { it.toFloatOrNull() }
        val labels = listOf(getString(R.string.podcast_settings_speed_default)) + values.map(::formatSpeed)
        val checked = if (p.playbackSpeed <= 0f) 0
        else values.indexOfFirst { kotlin.math.abs(it - p.playbackSpeed) < 0.01f }.let { if (it < 0) -1 else it + 1 }
        DialogBuilder(requireContext())
            .setTitle(R.string.podcast_settings_speed)
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                val speed = if (which == 0) 0f else values[which - 1]
                save { setPlayback(it, p, speed = speed) }
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun pickSkip(intro: Boolean) {
        val p = podcast ?: return
        val current = if (intro) p.skipIntroSeconds else p.skipOutroSeconds
        val labels = SKIP_SECONDS.map { skipLabel(it, intro) }
        DialogBuilder(requireContext())
            .setTitle(if (intro) R.string.podcast_settings_intro else R.string.podcast_settings_outro)
            .setSingleChoiceItems(labels.toTypedArray(), SKIP_SECONDS.indexOf(current)) { dialog, which ->
                val seconds = SKIP_SECONDS[which]
                save { if (intro) setPlayback(it, p, intro = seconds) else setPlayback(it, p, outro = seconds) }
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Re-reads the row before writing, so two quick changes don't overwrite each other. */
    private suspend fun setPlayback(
        repository: PodcastRepository,
        p: Podcast,
        speed: Float? = null,
        intro: Int? = null,
        outro: Int? = null,
    ) {
        val latest = repository.getPodcast(p.id) ?: return
        repository.setPlaybackSettings(
            latest.id,
            speed ?: latest.playbackSpeed,
            intro ?: latest.skipIntroSeconds,
            outro ?: latest.skipOutroSeconds,
        )
    }

    /**
     * On the activity's scope, with the repository resolved now: a change picked just before the
     * sheet closes still lands, after this fragment has let go of its context.
     */
    private fun save(block: suspend (PodcastRepository) -> Unit) {
        val repository = requireContext().podcastRepository
        requireActivity().lifecycleScope.launch { block(repository) }
    }

    private fun formatSpeed(speed: Float): String = "${speed}×"

    companion object {
        private const val TAG = "podcast_settings_sheet"
        private const val ARG_PODCAST_ID = "podcast_id"
        private val SKIP_SECONDS = listOf(0, 5, 10, 15, 20, 30, 45, 60, 90, 120)

        fun show(activity: AppCompatActivity, podcastId: Long) {
            val fm = activity.supportFragmentManager
            if (fm.isStateSaved || fm.findFragmentByTag(TAG) != null) return
            PodcastSettingsSheet().apply { arguments = bundleOf(ARG_PODCAST_ID to podcastId) }.show(fm, TAG)
        }
    }
}
