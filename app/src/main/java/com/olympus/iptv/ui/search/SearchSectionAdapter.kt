package com.olympus.iptv.ui.search

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.olympus.iptv.R
import com.olympus.iptv.data.Channel
import com.olympus.iptv.databinding.ItemSearchSectionBinding

data class SearchSection(
    val title: String,
    val sectionKey: String,
    val channels: List<Channel>
)

class SearchSectionAdapter(
    private val isFavorite: (Channel, String) -> Boolean,
    private val onFavorite: (Channel, String) -> Unit,
    private val onClick: (Channel, Int, List<Channel>) -> Unit,
    private val onLongClick: (Channel, String) -> Unit = { _, _ -> },
    private val watchProgress: (Channel) -> Int? = { null }
) : RecyclerView.Adapter<SearchSectionAdapter.SectionHolder>() {

    private val sections = mutableListOf<SearchSection>()
    private val pool = RecyclerView.RecycledViewPool()

    fun submit(list: List<SearchSection>) {
        val previous = sections.toList()
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = previous.size
            override fun getNewListSize(): Int = list.size
            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                previous[oldItemPosition].sectionKey == list[newItemPosition].sectionKey
            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                val left = previous[oldItemPosition]
                val right = list[newItemPosition]
                return left.title == right.title &&
                    left.channels.map { it.id } == right.channels.map { it.id }
            }
        })
        sections.clear()
        sections.addAll(list)
        diff.dispatchUpdatesTo(this)
    }

    fun firstTile(recycler: RecyclerView): View? {
        val holder = recycler.findViewHolderForAdapterPosition(0) as? SectionHolder ?: return null
        val row = holder.row
        val tile = row.findViewHolderForAdapterPosition(0)?.itemView ?: return null
        return tile.findViewById(R.id.playTarget) ?: tile
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SectionHolder {
        val binding = ItemSearchSectionBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        binding.sectionRow.layoutManager = LinearLayoutManager(parent.context, LinearLayoutManager.HORIZONTAL, false)
        binding.sectionRow.setRecycledViewPool(pool)
        binding.sectionRow.itemAnimator = null
        binding.sectionRow.setHasFixedSize(false)
        binding.sectionRow.setItemViewCacheSize(8)
        return SectionHolder(binding)
    }

    override fun onBindViewHolder(holder: SectionHolder, position: Int) {
        holder.bind(sections[position])
    }

    override fun getItemCount(): Int = sections.size

    inner class SectionHolder(private val binding: ItemSearchSectionBinding) :
        RecyclerView.ViewHolder(binding.root) {

        val row: RecyclerView get() = binding.sectionRow

        fun bind(section: SearchSection) {
            binding.sectionTitle.text = section.title
            val adapter = SearchTileAdapter(
                sectionKey = section.sectionKey,
                isFavorite = isFavorite,
                onFavorite = onFavorite,
                onClick = onClick,
                onLongClick = onLongClick,
                watchProgress = watchProgress
            )
            binding.sectionRow.adapter = adapter
            adapter.submit(section.channels)
            adapter.prefetch(binding.root.context, 0, 12)
            binding.sectionRow.clearOnScrollListeners()
            binding.sectionRow.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    val idle = newState == RecyclerView.SCROLL_STATE_IDLE
                    adapter.setScrolling(!idle)
                    if (!idle) return
                    val layout = recyclerView.layoutManager as? LinearLayoutManager ?: return
                    val first = layout.findFirstVisibleItemPosition()
                    val last = layout.findLastVisibleItemPosition()
                    adapter.refreshLogos(first, last)
                    adapter.prefetch(recyclerView.context, last + 1, 12)
                }
            })
        }
    }
}
