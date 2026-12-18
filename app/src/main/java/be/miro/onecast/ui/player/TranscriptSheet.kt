package be.miro.onecast.ui.player

import be.miro.onecast.ui.Material3
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.LinearSmoothScroller
import androidx.recyclerview.widget.RecyclerView
import be.miro.onecast.R
import be.miro.onecast.databinding.SheetTranscriptBinding
import be.miro.onecast.feed.Transcript
import be.miro.onecast.feed.TranscriptLine
import be.miro.onecast.playback.MediaItems
import be.miro.onecast.podcastRepository
import be.miro.onecast.ui.AmoledTheme
import be.miro.onecast.ui.DesignTokens
import be.miro.onecast.ui.ExpressiveTheme
import be.miro.onecast.ui.MediaActivity
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The episode's transcript as a sheet over the player. A timed transcript follows playback — the
 * passage being spoken is highlighted and kept in view — and tapping a passage jumps there. Scrolling
 * by hand stops the following for a few seconds so the user can read ahead or back.
 */
class TranscriptSheet : BottomSheetDialogFragment() {

    private var _binding: SheetTranscriptBinding? = null
    private val binding get() = _binding!!

    private val episodeId: Long get() = requireArguments().getLong(ARG_EPISODE_ID)
    private val host: MediaActivity get() = requireActivity() as MediaActivity

    private var transcript: Transcript? = null
    private var adapter: LineAdapter? = null

    /** When the user last scrolled by hand; following pauses until a while after. */
    private var userScrolledAt = 0L

    override fun getTheme(): Int = R.style.Onecast_BottomSheetDialog

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        // The activity's context, not the dialog's — see QueueSheet.
        _binding = SheetTranscriptBinding.inflate(inflater.cloneInContext(requireActivity()), container, false)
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
        binding.transcriptList.layoutManager = LinearLayoutManager(requireContext())
        // A drag on the list is the user reading: stop following for now.
        binding.transcriptList.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_MOVE) userScrolledAt = System.currentTimeMillis()
            false
        }
        binding.transcriptRetry.setOnClickListener { load() }
        load()

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    follow()
                    delay(FOLLOW_INTERVAL_MS)
                }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
        adapter = null
    }

    private fun load() {
        showStatus(loading = true)
        val id = episodeId
        viewLifecycleOwner.lifecycleScope.launch {
            val loaded = requireContext().podcastRepository.loadTranscript(id)
            if (_binding == null) return@launch
            if (loaded == null) {
                showStatus(loading = false)
                return@launch
            }
            transcript = loaded
            val lineAdapter = LineAdapter(requireContext(), loaded.lines, loaded.timed) { line ->
                val controller = host.playerConnection.controller ?: return@LineAdapter
                if (MediaItems.episodeId(controller.currentMediaItem) != id) return@LineAdapter
                controller.seekTo(line.startMs)
                userScrolledAt = 0L // jumped there on purpose: follow from here
            }
            adapter = lineAdapter
            binding.transcriptList.adapter = lineAdapter
            binding.transcriptStatus.visibility = View.GONE
            binding.transcriptList.visibility = View.VISIBLE
            binding.transcriptNote.visibility = if (loaded.timed) View.GONE else View.VISIBLE
            follow(jump = true)
        }
    }

    private fun showStatus(loading: Boolean) {
        binding.transcriptList.visibility = View.GONE
        binding.transcriptStatus.visibility = View.VISIBLE
        binding.transcriptProgress.visibility = if (loading) View.VISIBLE else View.GONE
        binding.transcriptRetry.visibility = if (loading) View.GONE else View.VISIBLE
        binding.transcriptMessage.setText(if (loading) R.string.transcript_loading else R.string.transcript_failed)
    }

    /** Highlights the passage being spoken and, unless the user is reading elsewhere, scrolls to it. */
    private fun follow(jump: Boolean = false) {
        val t = transcript ?: return
        val lineAdapter = adapter ?: return
        if (!t.timed) return
        val controller = host.playerConnection.controller ?: return
        // Another episode is playing now: this transcript no longer follows anything.
        if (MediaItems.episodeId(controller.currentMediaItem) != episodeId) {
            lineAdapter.setCurrent(-1)
            return
        }
        val index = t.indexAt(controller.currentPosition)
        val changed = lineAdapter.setCurrent(index)
        if (index < 0) return
        val reading = System.currentTimeMillis() - userScrolledAt < READING_PAUSE_MS
        if (jump) {
            (binding.transcriptList.layoutManager as LinearLayoutManager)
                .scrollToPositionWithOffset(index, topOffset())
        } else if (changed && !reading) {
            val scroller = object : LinearSmoothScroller(requireContext()) {
                override fun getVerticalSnapPreference() = SNAP_TO_START
                override fun calculateDtToFit(viewStart: Int, viewEnd: Int, boxStart: Int, boxEnd: Int, snapPreference: Int) =
                    boxStart + topOffset() - viewStart
                override fun calculateSpeedPerPixel(displayMetrics: DisplayMetrics) =
                    SCROLL_MS_PER_INCH / displayMetrics.densityDpi
            }
            scroller.targetPosition = index
            binding.transcriptList.layoutManager?.startSmoothScroll(scroller)
        }
    }

    /** The playing passage sits a little below the top, with the one before it still in sight. */
    private fun topOffset(): Int = (binding.transcriptList.height * 0.25f).toInt()

    private class LineAdapter(
        context: Context,
        private val lines: List<TranscriptLine>,
        private val timed: Boolean,
        private val onTap: (TranscriptLine) -> Unit,
    ) : RecyclerView.Adapter<LineAdapter.Holder>() {

        private var current = -1
        private val accent = ExpressiveTheme.accentText(context)
        private val primary = themeColor(context, android.R.attr.textColorPrimary)
        private val secondary = themeColor(context, android.R.attr.textColorSecondary)

        /** Returns true when the highlighted passage changed. */
        fun setCurrent(index: Int): Boolean {
            if (index == current) return false
            val previous = current
            current = index
            if (previous in lines.indices) notifyItemChanged(previous)
            if (index in lines.indices) notifyItemChanged(index)
            return true
        }

        override fun getItemCount() = lines.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_transcript_line, parent, false))

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val line = lines[position]
            // The speaker is named where it changes, not on every passage.
            val speaker = line.speaker?.takeIf { position == 0 || lines[position - 1].speaker != it }
            holder.speaker.text = speaker
            holder.speaker.visibility = if (speaker == null) View.GONE else View.VISIBLE
            holder.text.text = line.text
            val isCurrent = position == current
            // Colour plus weight, so the playing passage doesn't rely on colour alone.
            holder.text.setTextColor(
                when {
                    !timed -> primary
                    isCurrent -> accent
                    position < current -> secondary
                    else -> primary
                },
            )
            holder.text.typeface = if (isCurrent) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            holder.itemView.isClickable = timed
            holder.itemView.setOnClickListener(if (timed) View.OnClickListener { onTap(line) } else null)
        }

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val speaker: TextView = view.findViewById(R.id.line_speaker)
            val text: TextView = view.findViewById(R.id.line_text)
        }

        private fun themeColor(context: Context, attr: Int): Int {
            val tv = TypedValue()
            context.theme.resolveAttribute(attr, tv, true)
            return if (tv.resourceId != 0) ContextCompat.getColor(context, tv.resourceId) else tv.data
        }
    }

    companion object {
        private const val TAG = "transcript_sheet"
        private const val ARG_EPISODE_ID = "episode_id"
        private const val FOLLOW_INTERVAL_MS = 400L
        private const val READING_PAUSE_MS = 5_000L
        private const val SCROLL_MS_PER_INCH = 60f

        fun show(activity: AppCompatActivity, episodeId: Long) {
            val fm = activity.supportFragmentManager
            if (fm.isStateSaved || fm.findFragmentByTag(TAG) != null) return
            TranscriptSheet().apply { arguments = bundleOf(ARG_EPISODE_ID to episodeId) }.show(fm, TAG)
        }
    }
}
