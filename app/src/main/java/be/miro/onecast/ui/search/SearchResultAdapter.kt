package be.miro.onecast.ui.search

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import be.miro.onecast.R
import be.miro.onecast.feed.PodcastSearchResult
import com.bumptech.glide.Glide
import com.bumptech.glide.load.resource.bitmap.CenterCrop
import com.bumptech.glide.load.resource.bitmap.RoundedCorners
import be.miro.onecast.ui.DesignTokens

class SearchResultAdapter(
    private val onClick: (PodcastSearchResult) -> Unit,
) : RecyclerView.Adapter<SearchResultAdapter.Holder>() {

    private var items: List<PodcastSearchResult> = emptyList()

    fun submit(items: List<PodcastSearchResult>) {
        this.items = items
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_search_result, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])

    override fun getItemCount(): Int = items.size

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val art: ImageView = view.findViewById(R.id.result_art)
        private val title: TextView = view.findViewById(R.id.result_title)
        private val author: TextView = view.findViewById(R.id.result_author)

        fun bind(result: PodcastSearchResult) {
            title.text = result.title
            author.text = result.author ?: ""
            Glide.with(art)
                .load(result.artworkUrl)
                .transform(CenterCrop(), RoundedCorners(DesignTokens.radiusSm(art.context).toInt()))
                .placeholder(R.drawable.bg_art_placeholder)
                .into(art)
            itemView.setOnClickListener { onClick(result) }
        }
    }
}
