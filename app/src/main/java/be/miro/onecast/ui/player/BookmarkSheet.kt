package be.miro.onecast.ui.player

import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.os.bundleOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import be.miro.onecast.R
import be.miro.onecast.data.Bookmark
import be.miro.onecast.data.Episode
import be.miro.onecast.databinding.SheetBookmarksBinding
import be.miro.onecast.podcastRepository
import be.miro.onecast.ui.AmoledTheme
import be.miro.onecast.ui.DesignTokens
import be.miro.onecast.ui.DialogBuilder
import be.miro.onecast.ui.Format
import be.miro.onecast.ui.Material3
import be.miro.onecast.ui.MediaActivity
import be.miro.onecast.ui.canShareLink
import be.miro.onecast.ui.shareEpisodeAt
import be.miro.onecast.ui.showUndo
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The playing episode's bookmarks: save the current moment with an optional note, tap one to jump
 * there, share one as a link that starts at that time.
 */
class BookmarkSheet : BottomSheetDialogFragment() {

    private var _binding: SheetBookmarksBinding? = null
    private val binding get() = _binding!!

    private val episodeId: Long get() = requireArguments().getLong(ARG_EPISODE_ID)
    private val host: MediaActivity get() = requireActivity() as MediaActivity

    private var episode: Episode? = null

    override fun getTheme(): Int = R.style.Onecast_BottomSheetDialog

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        // The activity's context, not the dialog's — see QueueSheet.
        _binding = SheetBookmarksBinding.inflate(inflater.cloneInContext(requireActivity()), container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        // M3 press motion for views inflated after onStart.
        Material3.decorateTree(view)
        if (AmoledTheme.isActive(requireContext())) {
            view.background?.mutate()?.setTint(Color.BLACK)
            dialog?.window?.navigationBarColor = Color.BLACK
        } else {
            dialog?.window?.navigationBarColor = DesignTokens.surfaceRaised(requireContext())
        }

        val adapter = BookmarkAdapter(onOpen = ::jumpTo, onMore = ::showMenu)
        binding.bookmarkList.layoutManager = LinearLayoutManager(requireContext())
        binding.bookmarkList.adapter = adapter
        binding.bookmarkAdd.setOnClickListener { currentPosition()?.let(::add) }

        val repository = requireContext().podcastRepository
        viewLifecycleOwner.lifecycleScope.launch {
            episode = repository.getEpisode(episodeId)
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    repository.observeBookmarks(episodeId).collect { bookmarks ->
                        adapter.submitList(bookmarks)
                        binding.bookmarkEmpty.visibility = if (bookmarks.isEmpty()) View.VISIBLE else View.GONE
                    }
                }
                // The button says which moment it would save, so it moves along with playback.
                while (true) {
                    renderAdd()
                    delay(POSITION_INTERVAL_MS)
                }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    /** Where the episode is now, or null when the player has moved on to another one. */
    private fun currentPosition(): Long? =
        host.playerConnection.controller?.currentPosition
            ?.takeIf { host.playerConnection.isCurrent(episodeId) }

    private fun renderAdd() {
        val position = currentPosition()
        binding.bookmarkAdd.isEnabled = position != null
        if (position != null) binding.bookmarkAdd.text = getString(R.string.bookmark_add_at, Format.clock(position))
    }

    private fun jumpTo(bookmark: Bookmark) {
        if (currentPosition() != null) host.playerConnection.seekTo(bookmark.positionMs)
    }

    private fun add(positionMs: Long) {
        val activity = host
        val id = episodeId
        editNote(getString(R.string.bookmark_at, Format.clock(positionMs)), "") { note ->
            activity.lifecycleScope.launch { activity.podcastRepository.addBookmark(id, positionMs, note) }
        }
    }

    private fun showMenu(bookmark: Bookmark, anchor: View) {
        val popup = PopupMenu(host, anchor)
        val episode = episode
        popup.menu.add(0, MENU_EDIT, 0, if (bookmark.note.isEmpty()) R.string.bookmark_add_note else R.string.bookmark_edit_note)
        if (episode != null && episode.canShareLink) popup.menu.add(0, MENU_SHARE, 1, R.string.bookmark_share)
        popup.menu.add(0, MENU_DELETE, 2, R.string.delete)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_EDIT -> edit(bookmark)
                MENU_SHARE -> episode?.let { shareEpisodeAt(host, it, bookmark.positionMs, bookmark.note) }
                MENU_DELETE -> delete(bookmark)
            }
            true
        }
        popup.show()
    }

    private fun edit(bookmark: Bookmark) {
        val activity = host
        editNote(getString(R.string.bookmark_at, Format.clock(bookmark.positionMs)), bookmark.note) { note ->
            activity.lifecycleScope.launch { activity.podcastRepository.setBookmarkNote(bookmark.id, note) }
        }
    }

    private fun delete(bookmark: Bookmark) {
        val activity = host
        val sheet = view ?: return
        // Resolved now: the sheet may be gone (where getString throws) once the write is done.
        val message = getString(R.string.bookmark_deleted)
        activity.lifecycleScope.launch {
            val repository = activity.podcastRepository
            repository.deleteBookmark(bookmark.id)
            val root = if (sheet.isAttachedToWindow) sheet else activity.findViewById(android.R.id.content)
            showUndo(root, message) {
                activity.lifecycleScope.launch { repository.restoreBookmark(bookmark) }
            }
        }
    }

    private fun editNote(title: String, note: String, onSave: (String) -> Unit) {
        val content = LayoutInflater.from(host).inflate(R.layout.dialog_bookmark_note, null)
        val field = content.findViewById<EditText>(R.id.note_field)
        field.setText(note)
        field.setSelection(note.length)
        val dialog = DialogBuilder(host)
            .setTitle(title)
            .setView(content)
            .setPositiveButton(R.string.custom_save) { _, _ -> onSave(field.text.toString().trim()) }
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        field.requestFocus()
    }

    private class BookmarkAdapter(
        private val onOpen: (Bookmark) -> Unit,
        private val onMore: (Bookmark, View) -> Unit,
    ) : ListAdapter<Bookmark, BookmarkAdapter.Holder>(DIFF) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_bookmark, parent, false))

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val bookmark = getItem(position)
            holder.time.text = Format.clock(bookmark.positionMs)
            holder.note.text = bookmark.note
            holder.note.visibility = if (bookmark.note.isEmpty()) View.GONE else View.VISIBLE
            holder.itemView.setOnClickListener { onOpen(bookmark) }
            holder.more.setOnClickListener { onMore(bookmark, it) }
        }

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val time: TextView = view.findViewById(R.id.bookmark_time)
            val note: TextView = view.findViewById(R.id.bookmark_note)
            val more: View = view.findViewById(R.id.bookmark_more)
        }
    }

    companion object {
        private const val TAG = "bookmark_sheet"
        private const val ARG_EPISODE_ID = "episode_id"
        private const val POSITION_INTERVAL_MS = 500L
        private const val MENU_EDIT = 1
        private const val MENU_SHARE = 2
        private const val MENU_DELETE = 3

        private val DIFF = object : DiffUtil.ItemCallback<Bookmark>() {
            override fun areItemsTheSame(old: Bookmark, new: Bookmark) = old.id == new.id
            override fun areContentsTheSame(old: Bookmark, new: Bookmark) = old == new
        }

        fun show(activity: AppCompatActivity, episodeId: Long) {
            val fm = activity.supportFragmentManager
            if (fm.isStateSaved || fm.findFragmentByTag(TAG) != null) return
            BookmarkSheet().apply { arguments = bundleOf(ARG_EPISODE_ID to episodeId) }.show(fm, TAG)
        }
    }
}
