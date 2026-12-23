package be.miro.onecast.ui.newepisodes

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import be.miro.onecast.R
import be.miro.onecast.data.NewEpisode
import be.miro.onecast.ui.DesignTokens
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.bitmap.CenterCrop
import com.bumptech.glide.load.resource.bitmap.RoundedCorners

/** Unplayed episodes from all podcasts: tap to play, with buttons to queue and to mark played. */
class NewEpisodesAdapter(
    private val onPlay: (NewEpisode) -> Unit,
    private val onToggleQueued: (Row) -> Unit,
    private val onMarkPlayed: (NewEpisode) -> Unit,
    private val onLongPress: (Row, View) -> Unit,
) : ListAdapter<NewEpisodesAdapter.Row, NewEpisodesAdapter.Holder>(DIFF) {

    /** [meta] is the finished second line, so a row only rebinds when what it says changes. */
    data class Row(val episode: NewEpisode, val meta: String, val queued: Boolean)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_new_episode, parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(getItem(position))

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val art: ImageView = view.findViewById(R.id.new_art)
        private val title: TextView = view.findViewById(R.id.new_title)
        private val meta: TextView = view.findViewById(R.id.new_meta)
        private val queue: ImageButton = view.findViewById(R.id.new_queue)
        private val played: ImageButton = view.findViewById(R.id.new_played)

        fun bind(row: Row) {
            val episode = row.episode
            title.text = episode.title
            meta.text = row.meta
            // Another shape, not just another colour, once it's queued.
            queue.setImageResource(if (row.queued) R.drawable.ic_queue_added else R.drawable.ic_queue_add)
            queue.contentDescription =
                queue.context.getString(if (row.queued) R.string.queue_remove else R.string.queue_add)
            Glide.with(art)
                .load(episode.imageUrl ?: episode.podcastArtwork)
                .transform(CenterCrop(), RoundedCorners(DesignTokens.radiusSm(art.context).toInt()))
                .placeholder(R.drawable.bg_art_placeholder)
                .into(art)
            itemView.setOnClickListener { onPlay(episode) }
            itemView.setOnLongClickListener {
                onLongPress(row, itemView)
                true
            }
            queue.setOnClickListener { onToggleQueued(row) }
            played.setOnClickListener { onMarkPlayed(episode) }
        }
    }

    private companion object {
        val DIFF = object : DiffUtil.ItemCallback<Row>() {
            override fun areItemsTheSame(old: Row, new: Row) = old.episode.id == new.episode.id

            // Not the position: it's saved every few seconds while playing, and the row shows minutes.
            override fun areContentsTheSame(old: Row, new: Row) =
                old.copy(episode = old.episode.copy(positionMs = new.episode.positionMs)) == new
        }
    }
}
