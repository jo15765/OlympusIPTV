package com.olympus.iptv.ui.search

import android.content.Context
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import coil3.load
import coil3.request.error
import coil3.request.placeholder
import com.olympus.iptv.R
import com.olympus.iptv.ui.channelLogo
import com.olympus.iptv.ui.prefetchLogos
import com.olympus.iptv.data.Channel
import com.olympus.iptv.data.ContentKind
import com.olympus.iptv.data.Titles
import com.olympus.iptv.databinding.ItemSearchTileBinding

private val SEARCH_YEAR_REGEX = Regex("""\b(19|20)\d{2}\b""")

class SearchTileAdapter(
    private val sectionKey: String,
    private val isFavorite: (Channel, String) -> Boolean,
    private val onFavorite: (Channel, String) -> Unit,
    private val onClick: (Channel, Int, List<Channel>) -> Unit,
    private val onLongClick: (Channel, String) -> Unit = { _, _ -> },
    private val watchProgress: (Channel) -> Int? = { null }
) : RecyclerView.Adapter<SearchTileAdapter.TileHolder>() {

    private val items = mutableListOf<Channel>()
    private var scrolling = false

    fun setScrolling(active: Boolean) {
        scrolling = active
    }

    fun refreshLogos(first: Int, last: Int) {
        scrolling = false
        if (first < 0 || last < first || first >= items.size) return
        val end = last.coerceAtMost(items.lastIndex)
        notifyItemRangeChanged(first, end - first + 1, PAYLOAD_LOGO)
    }

    fun prefetch(context: Context, start: Int, count: Int) {
        if (start < 0 || count <= 0 || start >= items.size) return
        val urls = ArrayList<String>(count)
        val end = (start + count).coerceAtMost(items.size)
        for (index in start until end) {
            items[index].logoUrl?.takeIf { it.isNotBlank() }?.let { urls.add(it) }
        }
        val px = (120 * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)
        prefetchLogos(context, urls, px)
    }

    fun submit(list: List<Channel>) {
        val previous = items.toList()
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = previous.size
            override fun getNewListSize(): Int = list.size
            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                previous[oldItemPosition].id == list[newItemPosition].id
            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                val left = previous[oldItemPosition]
                val right = list[newItemPosition]
                return left.name == right.name &&
                    left.logoUrl == right.logoUrl &&
                    left.groupTitle == right.groupTitle
            }
        })
        items.clear()
        items.addAll(list)
        diff.dispatchUpdatesTo(this)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TileHolder {
        val inflater = LayoutInflater.from(parent.context)
        return TileHolder(ItemSearchTileBinding.inflate(inflater, parent, false))
    }

    override fun onBindViewHolder(holder: TileHolder, position: Int) {
        holder.bind(items[position], position)
    }

    override fun onBindViewHolder(holder: TileHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains(PAYLOAD_LOGO)) {
            holder.bindLogo(items[position])
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    override fun getItemCount(): Int = items.size

    inner class TileHolder(private val binding: ItemSearchTileBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(item: Channel, index: Int) {
            binding.name.text = if (item.kind == ContentKind.VOD || !item.seriesId.isNullOrBlank()) {
                Titles.clean(item.name)
            } else {
                item.name
            }
            binding.group.text = item.groupTitle.orEmpty()
            paintTileChrome(item)
            val saved = isFavorite(item, sectionKey)
            binding.favorite.setImageResource(if (saved) R.drawable.ic_star else R.drawable.ic_star_outline)
            binding.favorite.imageTintList = android.content.res.ColorStateList.valueOf(
                binding.root.context.getColor(if (saved) R.color.accent else R.color.text_secondary)
            )
            bindLogo(item)
            binding.playTarget.setOnClickListener {
                onClick(item, index, items)
            }
            binding.playTarget.setOnLongClickListener {
                onLongClick(item, sectionKey)
                true
            }
            binding.favorite.setOnClickListener {
                onFavorite(item, sectionKey)
            }
        }

        private fun paintTileChrome(item: Channel) {
            val vod = item.kind == ContentKind.VOD || !item.seriesId.isNullOrBlank()
            val rating = if (!vod) null else {
                com.olympus.iptv.playlist.TitleRatings.peek(item.name, !item.seriesId.isNullOrBlank())
                    ?.ratings?.firstOrNull()?.scoreLabel
            }
            if (rating.isNullOrBlank()) {
                binding.ratingBadge.visibility = android.view.View.GONE
            } else {
                val number = rating.substringBefore('/').substringBefore('%').trim()
                binding.ratingBadge.text = "★ $number"
                binding.ratingBadge.visibility = android.view.View.VISIBLE
            }
            val year = SEARCH_YEAR_REGEX.find(item.name)?.value
            if (year.isNullOrBlank()) {
                binding.tileMeta.visibility = android.view.View.GONE
            } else {
                binding.tileMeta.text = year
                binding.tileMeta.visibility = android.view.View.VISIBLE
            }
            val progress = watchProgress(item)
            if (progress == null || progress <= 0) {
                binding.watchProgress.visibility = android.view.View.GONE
            } else {
                binding.watchProgress.progress = progress.coerceIn(1, 1000)
                binding.watchProgress.visibility = android.view.View.VISIBLE
            }
        }

        fun bindLogo(item: Channel?) {
            if (item == null || scrolling || item.logoUrl.isNullOrBlank()) {
                binding.logo.setImageResource(R.drawable.ic_channel_placeholder)
                return
            }
            binding.logo.load(item.logoUrl) {
                channelLogo((120 * binding.logo.resources.displayMetrics.density).toInt().coerceAtLeast(1))
                placeholder(R.drawable.ic_channel_placeholder)
                error(R.drawable.ic_channel_placeholder)
            }
        }
    }

    companion object {
        private const val PAYLOAD_LOGO = "logo"
    }
}
