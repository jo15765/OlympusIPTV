package com.olympus.iptv.ui.browse

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.recyclerview.widget.RecyclerView
import coil3.load
import coil3.request.error
import coil3.request.placeholder
import coil3.size.Scale
import com.olympus.iptv.R
import com.olympus.iptv.data.Category
import com.olympus.iptv.databinding.ItemCategoryBinding
import com.olympus.iptv.playlist.DispatcharrGroups
import com.olympus.iptv.playlist.PlaylistLoader
import com.olympus.iptv.ui.FocusMotion
import com.olympus.iptv.ui.Haptics
import com.olympus.iptv.ui.channelLogo
import java.util.concurrent.atomic.AtomicInteger

class CategoryAdapter(
    private val onSelect: (Category, Boolean) -> Unit,
    private val detail: (Category) -> String,
    private val icon: (Category) -> Int,
    private val onHold: (Category) -> Unit = {},
    private val locked: (Category) -> Boolean = { false },
    private val previewLogos: (Category) -> List<String> = { emptyList() },
    private val liveGroup: (Category) -> Boolean = { false }
) : RecyclerView.Adapter<CategoryAdapter.Holder>() {

    enum class GenreFilter(val label: String) {
        ALL("All"),
        SPORTS("Sports"),
        NEWS("News"),
        LOCALS("Locals"),
        ENTERTAINMENT("Entertainment"),
        KIDS("Kids")
    }

    private val allItems = mutableListOf<Category>()
    private val items = mutableListOf<Category>()
    private val submitGeneration = AtomicInteger()
    private var selectedId: String? = null
    private var filterQuery = ""
    private var genreFilter = GenreFilter.ALL

    var phoneListMode = false
    var textOnly = false

    init {
        setHasStableIds(true)
    }

    fun submit(list: List<Category>, selectedId: String?) {
        val sameItems = allItems.size == list.size && allItems.indices.all { index ->
            val current = allItems[index]
            val next = list[index]
            current.id == next.id && current.name == next.name
        }
        if (sameItems) {
            if (this.selectedId != selectedId) setSelected(selectedId)
            return
        }
        if (allItems.isNotEmpty() && allItems.size == list.size && allItems.indices.all { allItems[it].id == list[it].id }) {
            for (index in list.indices) {
                if (allItems[index].name != list[index].name) {
                    allItems[index] = list[index]
                }
            }
            this.selectedId = selectedId
            applyFilter(filterQuery, force = true)
            return
        }
        if (allItems.isNotEmpty() && filterQuery.isBlank() && preservesOrder(list)) {
            insertArrivals(list, selectedId)
            return
        }
        allItems.clear()
        allItems.addAll(list)
        this.selectedId = selectedId
        applyFilter(filterQuery, force = true)
    }

    fun setFilter(query: String) {
        applyFilter(query.trim(), genreFilter, force = false)
    }

    fun setGenreFilter(genre: GenreFilter) {
        applyFilter(filterQuery, genre, force = false)
    }

    fun currentGenreFilter(): GenreFilter = genreFilter

    private fun matchesText(category: Category, query: String): Boolean {
        if (query.isBlank()) return true
        if (category.name.contains(query, ignoreCase = true) ||
            category.id.contains(query, ignoreCase = true)
        ) {
            return true
        }
        return category.id == PlaylistLoader.FAVORITES_ID && DispatcharrGroups.isFavorites(query)
    }

    private fun matchesGenre(category: Category, genre: GenreFilter): Boolean {
        if (genre == GenreFilter.ALL) return true

        if (category.id.startsWith("__")) return true
        val lower = category.name.lowercase()
        return when (genre) {
            GenreFilter.ALL -> true
            GenreFilter.SPORTS ->
                "sport" in lower || "espn" in lower || "nfl" in lower || "nba" in lower ||
                    "mlb" in lower || "nhl" in lower || "mls" in lower || "ufc" in lower ||
                    "ppv" in lower || "dazn" in lower || "ncaa" in lower || "soccer" in lower ||
                    "football" in lower || "baseball" in lower || "hockey" in lower || "golf" in lower ||
                    "racing" in lower || "f1" in lower || "nascar" in lower || "fox sports" in lower
            GenreFilter.NEWS ->
                "news" in lower || "cnn" in lower || "msnbc" in lower || "fox news" in lower ||
                    "cnbc" in lower || "bloomberg" in lower || "weather" in lower || "bbc" in lower ||
                    "c-span" in lower || "cspan" in lower
            GenreFilter.LOCALS ->
                "local" in lower || "abc" in lower || "cbs" in lower || "nbc" in lower ||
                    "fox" in lower || "pbs" in lower || "cw" in lower || "network" in lower ||
                    "affiliate" in lower || "east" in lower || "west" in lower
            GenreFilter.KIDS ->
                "kid" in lower || "disney" in lower || "nick" in lower || "cartoon" in lower ||
                    "family" in lower || "junior" in lower || "boomerang" in lower || "pbs kids" in lower
            GenreFilter.ENTERTAINMENT ->
                "entertain" in lower || "movie" in lower || "cinema" in lower || "hbo" in lower ||
                    "showtime" in lower || "starz" in lower || "comedy" in lower || "drama" in lower ||
                    "music" in lower || "mtv" in lower || "hgtv" in lower || "food" in lower ||
                    "discovery" in lower || "history" in lower || "a&e" in lower || "bravo" in lower ||
                    "amc" in lower || "tnt" in lower || "tbs" in lower || "usa" in lower || "syfy" in lower ||
                    "hallmark" in lower || "lifetime" in lower || "24/7" in lower
        }
    }

    private fun applyFilter(query: String, genre: GenreFilter = genreFilter, force: Boolean = false) {
        val normalized = query.trim()
        if (!force && normalized.equals(filterQuery, ignoreCase = true) && genre == genreFilter && items.isNotEmpty()) return
        filterQuery = normalized
        genreFilter = genre
        val next = allItems.filter { category ->
            matchesText(category, normalized) && matchesGenre(category, genre)
        }
        val old = items.toList()
        if (old.isEmpty() || next.isEmpty()) {
            val previous = items.size
            items.clear()
            items.addAll(next)
            val shared = minOf(previous, items.size)
            if (shared > 0) notifyItemRangeChanged(0, shared)
            if (items.size > previous) notifyItemRangeInserted(previous, items.size - previous)
            else if (previous > items.size) notifyItemRangeRemoved(items.size, previous - items.size)
            return
        }
        val token = submitGeneration.incrementAndGet()
        ListDiff.dispatch(
            submitGeneration,
            token,
            old,
            next,
            sameItem = { left, right -> left.id == right.id },
            sameContent = { left, right ->
                left.name == right.name && (left.id == selectedId) == (right.id == selectedId)
            },
            payload = { left, right -> if (left.name == right.name) DETAIL else null }
        ) { diff, rows ->
            items.clear()
            items.addAll(rows)
            diff.dispatchUpdatesTo(this)
        }
    }

    override fun getItemId(position: Int): Long = stableRowId(items.getOrNull(position)?.id)

    private fun preservesOrder(list: List<Category>): Boolean {
        var index = 0
        for (item in list) {
            if (index < allItems.size && allItems[index].id == item.id) index++
        }
        return index == allItems.size
    }

    private fun insertArrivals(list: List<Category>, selectedId: String?) {
        var index = 0
        for (item in list) {
            if (index < allItems.size && allItems[index].id == item.id) {
                index++
            } else {
                allItems.add(index, item)
                index++
            }
        }
        this.selectedId = selectedId
        applyFilter(filterQuery, force = true)
    }

    fun categories(): List<Category> = items.toList()

    fun selectedPosition(): Int {
        val index = items.indexOfFirst { it.id == selectedId }
        return if (index >= 0) index else 0
    }

    fun setSelected(id: String?) {
        if (selectedId == id) return
        val old = items.indexOfFirst { it.id == selectedId }
        selectedId = id
        val next = items.indexOfFirst { it.id == id }
        if (old >= 0) notifyItemChanged(old)
        if (next >= 0 && next != old) notifyItemChanged(next)
    }

    fun refreshDetails() {
        if (items.isNotEmpty()) notifyItemRangeChanged(0, items.size, DETAIL)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemCategoryBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty()) holder.showDetail(items[position]) else holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class Holder(private val binding: ItemCategoryBinding) :
        RecyclerView.ViewHolder(binding.root) {
        private var phoneStyled = false
        private var heightPosted = false
        private var railStyled = false
        private var cardStyled = false

        private fun syncPhoneHeight(density: Float) {
            val width = binding.root.width
            if (width > 0 && density > 0f) {
                val widthDp = width / density
                val grown = if (widthDp > 200f) {
                    (width * 0.72f).toInt().coerceAtMost(
                        (binding.root.resources.displayMetrics.heightPixels * 0.42f).toInt()
                    )
                } else {
                    (72 * density).toInt()
                }
                if (binding.root.minimumHeight != grown) binding.root.minimumHeight = grown
            } else if (!heightPosted) {
                val fallback = (72 * density).toInt()
                if (binding.root.minimumHeight < fallback) binding.root.minimumHeight = fallback
                heightPosted = true
                binding.root.post {
                    heightPosted = false
                    val w = binding.root.width
                    if (w <= 0 || density <= 0f) return@post
                    val widthDp = w / density
                    val grown = if (widthDp > 200f) {
                        (w * 0.72f).toInt().coerceAtMost(
                            (binding.root.resources.displayMetrics.heightPixels * 0.42f).toInt()
                        )
                    } else {
                        (72 * density).toInt()
                    }
                    if (binding.root.minimumHeight != grown) binding.root.minimumHeight = grown
                }
            }
        }

        fun bind(item: Category) {
            binding.label.text = com.olympus.iptv.data.NameImages.strip(item.name)
            binding.root.isSelected = item.id == selectedId
            val density = binding.root.resources.displayMetrics.density
            val margins = binding.root.layoutParams as? ViewGroup.MarginLayoutParams
            if (textOnly) {
                binding.logoStack.visibility = View.GONE
                binding.liveBadge.visibility = View.GONE
                binding.detail.visibility = View.GONE
                if (!railStyled) {
                    railStyled = true
                    cardStyled = false
                    phoneStyled = false
                    binding.label.maxLines = 1
                    binding.label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
                    binding.label.setTypeface(null, android.graphics.Typeface.NORMAL)
                    binding.root.setBackgroundResource(R.drawable.bg_rail_row)
                    binding.root.scaleX = 1f
                    binding.root.scaleY = 1f
                }
                if (binding.root.paddingLeft != 0 || binding.root.paddingTop != 0) {
                    binding.root.setPadding(0, 0, 0, 0)
                }
                val row = (30 * density).toInt()
                if (binding.root.minimumHeight != row) binding.root.minimumHeight = row
                val gap = (1 * density).toInt()
                if (margins != null && (margins.topMargin != gap || margins.leftMargin != 0)) {
                    margins.setMargins(0, gap, 0, gap)
                }
                binding.root.getChildAt(0)?.let { inner ->
                    val h = (10 * density).toInt()
                    val v = (3 * density).toInt()
                    if (inner.paddingLeft != h || inner.paddingTop != v) inner.setPadding(h, v, h, v)
                }
            } else {
                if (!cardStyled) {
                    cardStyled = true
                    railStyled = false
                    binding.label.maxLines = 2
                    binding.label.setTypeface(null, android.graphics.Typeface.BOLD)
                    binding.root.setBackgroundResource(R.drawable.bg_focusable)
                    val row = (54 * density).toInt()
                    if (binding.root.minimumHeight != row) binding.root.minimumHeight = row
                    val side = (6 * density).toInt()
                    val gap = (3 * density).toInt()
                    margins?.setMargins(side, gap, side, gap)
                }
                binding.logoStack.visibility = View.VISIBLE
                binding.icon.setImageResource(icon(item))
                binding.icon.imageTintList = android.content.res.ColorStateList.valueOf(genreTint(binding.root.context, item))
                bindPreviews(item)
                binding.liveBadge.visibility = if (liveGroup(item)) View.VISIBLE else View.GONE
            }
            showDetail(item)
            if (phoneListMode && !textOnly) {
                val density = binding.root.resources.displayMetrics.density
                if (!phoneStyled) {
                    phoneStyled = true
                    binding.root.isFocusableInTouchMode = false
                    androidx.core.widget.TextViewCompat.setAutoSizeTextTypeWithDefaults(
                        binding.label,
                        androidx.core.widget.TextViewCompat.AUTO_SIZE_TEXT_TYPE_NONE
                    )
                    androidx.core.widget.TextViewCompat.setAutoSizeTextTypeWithDefaults(
                        binding.detail,
                        androidx.core.widget.TextViewCompat.AUTO_SIZE_TEXT_TYPE_NONE
                    )
                    binding.label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16f)
                    binding.detail.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
                    val pad = (12 * density).toInt()
                    binding.root.setPadding(pad, pad, pad, pad)
                    val gap = (4 * density).toInt()
                    val cardParams = binding.root.layoutParams
                    if (cardParams != null) {
                        cardParams.width = ViewGroup.LayoutParams.MATCH_PARENT
                        (cardParams as? ViewGroup.MarginLayoutParams)?.setMargins(gap, gap, gap, gap)
                        binding.root.layoutParams = cardParams
                    }
                }
                syncPhoneHeight(density)
            }
            binding.root.setOnClickListener {
                if (phoneListMode) Haptics.tick(binding.root)
                onSelect(item, true)
            }
            binding.root.setOnLongClickListener {
                if (phoneListMode) Haptics.tick(binding.root)
                onHold(item)
                true
            }
            if (phoneListMode && !textOnly) {
                binding.root.onFocusChangeListener = null
                binding.root.scaleX = 1f
                binding.root.scaleY = 1f
                binding.root.elevation = 0f
                binding.label.alpha = 1f
                binding.detail.alpha = 1f
                binding.icon.alpha = 1f
            } else {
                val mark = { focused: Boolean -> item.id == selectedId || focused }
                binding.root.isSelected = mark(binding.root.isFocused)
                binding.root.setOnFocusChangeListener { _, hasFocus ->
                    if (!textOnly) FocusMotion.animate(binding.root, hasFocus)
                    binding.root.scaleX = 1f
                    binding.root.scaleY = 1f
                    binding.root.isSelected = mark(hasFocus)
                    paintFocusChrome(hasFocus)
                    if (hasFocus) {
                        onSelect(item, false)
                    }
                }
                if (!textOnly) FocusMotion.animate(binding.root, binding.root.isFocused)
                paintFocusChrome(binding.root.isFocused)
            }
        }

        private fun paintFocusChrome(active: Boolean) {
            if (textOnly) {
                binding.label.alpha = 1f
                return
            }
            val alpha = if (active) 1f else 0.55f
            binding.label.alpha = alpha
            binding.detail.alpha = if (active) 0.95f else 0.45f
            binding.icon.alpha = if (active) 1f else 0.5f
        }

        fun showDetail(item: Category) {
            binding.lock.visibility = if (locked(item)) View.VISIBLE else View.GONE
            if (textOnly) {
                binding.detail.visibility = View.GONE
                return
            }
            val text = detail(item)
            binding.detail.text = text
            binding.detail.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
        }

        private fun bindPreviews(item: Category) {
            val urls = previewLogos(item)
            if (urls.isEmpty()) {
                binding.icon.visibility = View.VISIBLE
                binding.preview0.visibility = View.GONE
                binding.preview1.visibility = View.GONE
                binding.preview2.visibility = View.GONE
                return
            }
            binding.icon.visibility = View.GONE
            val px = (28 * binding.root.resources.displayMetrics.density).toInt().coerceAtLeast(1)
            val views = listOf(binding.preview0, binding.preview1, binding.preview2)
            views.forEachIndexed { idx, view ->
                val u = urls.getOrNull(idx)
                if (u.isNullOrBlank()) {
                    view.visibility = View.GONE
                } else {
                    view.visibility = View.VISIBLE
                    loadPreview(view, u, px)
                }
            }
        }

        private fun loadPreview(view: ImageView, url: String, px: Int) {
            view.load(url) {
                channelLogo(px)
                scale(Scale.FILL)
                placeholder(R.drawable.ic_channel_placeholder)
                error(R.drawable.ic_channel_placeholder)
            }
        }
    }

    private fun genreTint(context: android.content.Context, item: Category): Int {
        val lower = item.name.lowercase()
        val res = when {
            "sport" in lower || "espn" in lower || "nfl" in lower || "nba" in lower || "mlb" in lower || "nhl" in lower -> R.color.epg_sports_stroke
            "movie" in lower || "cinema" in lower || "hbo" in lower || "showtime" in lower -> R.color.epg_movie_stroke
            "news" in lower || "cnn" in lower || "fox news" in lower || "msnbc" in lower -> R.color.epg_live_stroke
            else -> R.color.accent
        }
        return context.getColor(res)
    }

    private companion object {
        const val DETAIL = "detail"
    }
}
