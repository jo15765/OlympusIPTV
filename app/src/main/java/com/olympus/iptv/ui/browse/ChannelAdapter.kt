package com.olympus.iptv.ui.browse

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import android.graphics.drawable.GradientDrawable
import android.view.ViewOutlineProvider
import coil3.dispose
import coil3.load
import coil3.request.error
import coil3.request.placeholder
import coil3.request.transformations
import coil3.transform.RoundedCornersTransformation
import com.olympus.iptv.R
import com.olympus.iptv.ui.DeviceForm
import com.olympus.iptv.ui.FocusMotion
import com.olympus.iptv.ui.Haptics
import com.olympus.iptv.ui.channelLogo
import com.olympus.iptv.ui.prefetchLogos
import com.olympus.iptv.data.Channel
import java.util.concurrent.atomic.AtomicInteger
import com.olympus.iptv.data.ContentKind
import com.olympus.iptv.data.EpgNowNext
import com.olympus.iptv.databinding.ItemChannelBinding
import com.olympus.iptv.databinding.ItemPosterBinding

internal fun stableRowId(vararg parts: String?): Long {
    var hash = 1125899906842597L
    for (part in parts) {
        if (part == null) {
            hash = 31L * hash + 1L
            continue
        }
        for (index in 0 until part.length) hash = 31L * hash + part[index].code
        hash *= 31L
    }
    return hash
}

internal fun occurrenceRowId(id: String?, occurrence: Int, poster: Boolean = false): Long {
    var hash = stableRowId(id)
    if (poster) hash = hash xor 1L
    if (occurrence > 0) hash = hash xor (occurrence.toLong() * 0x9E3779B9L)
    return hash
}

class ChannelAdapter(
    private val onClick: (Channel) -> Unit,
    private val onLongClick: (Channel) -> Boolean = { false },
    private val onFocused: (Channel) -> Unit,
    private val onMove: (Channel, Int) -> Unit,
    private val isFavorite: (Channel) -> Boolean,
    private val onFavorite: (Channel) -> Unit,
    private val onRecord: (Channel) -> Unit,
    private val epgProvider: (Channel) -> EpgNowNext?,
    private val onWatched: (Channel) -> Unit = {}
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val items = mutableListOf<Channel>()
    private val indexById = HashMap<String, Int>()
    private var stableIds = LongArray(0)
    private val submitGeneration = AtomicInteger()
    private var accentTint: android.content.res.ColorStateList? = null
    private var mutedTint: android.content.res.ColorStateList? = null
    private var cachedAccentColor: Int? = null
    private var cachedPrimaryColor: Int? = null
    private var cachedSecondaryColor: Int? = null
    private var cachedTouchPrimary: Boolean? = null

    private fun isTouch(context: Context): Boolean =
        cachedTouchPrimary ?: DeviceForm.isTouchPrimary(context).also { cachedTouchPrimary = it }

    private fun accentColor(context: Context): Int =
        cachedAccentColor ?: context.getColor(R.color.accent).also { cachedAccentColor = it }

    private fun primaryColor(context: Context): Int =
        cachedPrimaryColor ?: context.getColor(R.color.text_primary).also { cachedPrimaryColor = it }

    private fun secondaryColor(context: Context): Int =
        cachedSecondaryColor ?: context.getColor(R.color.text_secondary).also { cachedSecondaryColor = it }

    private fun rebuildIndex() {
        indexById.clear()
        val ids = LongArray(items.size)
        val seen = HashMap<String, Int>(items.size)
        val poster = posterMode
        for (i in items.indices) {
            val id = items[i].id
            indexById.putIfAbsent(id, i)
            val copies = seen[id] ?: 0
            seen[id] = copies + 1
            ids[i] = occurrenceRowId(id, copies, poster)
        }
        stableIds = ids
    }

    init {
        setHasStableIds(true)
    }

    private var groupLabel: String? = null
    private var sequentialNumbers = false
    private var scrolling = false
    var continueLabel: (Channel) -> String? = { null }
    var playingId: String? = null
        private set
    var focusedId: String? = null
        private set

    var continueProgress: (Channel) -> Int? = { null }
    var posterRating: (Channel) -> String? = { null }
    var posterMeta: (Channel) -> String? = { null }
    var rebindForViewType = false
    var posterMode = false
        set(value) {
            if (field == value) return
            field = value
            rebindForViewType = true
            rebuildIndex()
        }
    var deferPhoneExtras = false
    var plainRows = false
        set(value) {
            if (field == value) return
            field = value
            if (!posterMode && itemCount > 0) notifyItemRangeChanged(0, itemCount)
        }
    var guideRowsFocusable = true
    var guideRowHeight = 0
    var unhealthy: (Channel) -> Boolean = { false }

    fun paintRowFocus(list: RecyclerView) {
        for (index in 0 until list.childCount) {
            val target = list.getChildAt(index).findViewById<View>(R.id.playTarget) ?: continue
            val allow = posterMode || guideRowsFocusable
            target.isFocusable = allow
            target.isFocusableInTouchMode = allow
        }
    }

    fun setPlaying(id: String?) {
        if (playingId == id) return
        val prev = playingId
        playingId = id
        if (items.isEmpty() || posterMode) return
        if (prev != null) {
            indexById[prev]?.let { notifyItemChanged(it, PAYLOAD_PLAYING) }
        }
        if (id != null) {
            indexById[id]?.let { notifyItemChanged(it, PAYLOAD_PLAYING) }
        }
    }

    fun setGuideFocused(id: String?) {
        if (focusedId == id) return
        val prev = focusedId
        focusedId = id
        if (posterMode || items.isEmpty()) return
        if (prev != null) {
            indexById[prev]?.let { notifyItemChanged(it, PAYLOAD_GUIDE_FOCUS) }
        }
        if (id != null) {
            indexById[id]?.let { notifyItemChanged(it, PAYLOAD_GUIDE_FOCUS) }
        }
    }

    fun submit(list: List<Channel>, groupLabel: String? = null, sequentialNumbers: Boolean = false) {
        if (rebindForViewType) {
            rebindForViewType = false
            this.groupLabel = groupLabel
            this.sequentialNumbers = sequentialNumbers
            items.clear()
            items.addAll(list)
            rebuildIndex()
            notifyDataSetChanged()
            return
        }
        val replaceAll = this.groupLabel != groupLabel ||
            this.sequentialNumbers != sequentialNumbers ||
            items.isEmpty() ||
            list.isEmpty()
        this.groupLabel = groupLabel
        this.sequentialNumbers = sequentialNumbers
        if (replaceAll) {
            replaceRows(list)
            return
        }
        val old = items.toList()
        if (old == list) return
        val next = list.toList()
        val token = submitGeneration.incrementAndGet()
        ListDiff.dispatch(
            submitGeneration,
            token,
            old,
            next,
            sameItem = { left, right -> left.id == right.id },
            sameContent = { left, right -> left == right },
            payload = { left, right ->
                if (left.name != right.name || left.number != right.number || left.streamUrl != right.streamUrl) {
                    null
                } else if (left.logoUrl != right.logoUrl) {
                    PAYLOAD_LOGO
                } else {
                    PAYLOAD_EPG
                }
            }
        ) { diff, rows ->
            items.clear()
            items.addAll(rows)
            rebuildIndex()
            diff.dispatchUpdatesTo(this)
        }
    }

    fun append(more: List<Channel>) {
        if (more.isEmpty()) return
        val start = items.size
        items.addAll(more)
        rebuildIndex()
        notifyItemRangeInserted(start, more.size)
    }

    private val details = HashMap<String, String>()

    fun setDetail(channelId: String, line: String) {
        if (line.isBlank()) return
        details[channelId] = line
        notifyEpgChanged(channelId)
    }

    private fun detailOf(id: String): String? = details[id]

    fun notifyEpgChanged(channelId: String) {
        indexById[channelId]?.let { notifyItemChanged(it, PAYLOAD_EPG) }
    }

    fun notifyFavoriteChanged(channelId: String) {
        indexById[channelId]?.let { notifyItemChanged(it, PAYLOAD_FAVORITE) }
    }

    fun removeAll(ids: Set<String>) {
        if (ids.isEmpty()) return
        var removed = 0
        for (index in items.indices.reversed()) {
            if (items[index].id !in ids) continue
            items.removeAt(index)
            notifyItemRemoved(index)
            removed += 1
        }
        if (removed > 0) rebuildIndex()
    }

    private fun replaceRows(list: List<Channel>) {
        val previous = items.size
        items.clear()
        items.addAll(list)
        rebuildIndex()
        val next = items.size
        val shared = minOf(previous, next)
        if (shared > 0) notifyItemRangeChanged(0, shared)
        if (next > previous) notifyItemRangeInserted(previous, next - previous)
        else if (previous > next) notifyItemRangeRemoved(next, previous - next)
    }

    fun remove(channelId: String) {
        val index = indexById[channelId] ?: return
        items.removeAt(index)
        rebuildIndex()
        notifyItemRemoved(index)
        if (index < items.size) notifyItemRangeChanged(index, items.size - index)
    }

    fun setScrolling(active: Boolean) {
        scrolling = active
    }

    fun isScrolling(): Boolean = scrolling

    fun prefetch(context: Context, start: Int, count: Int, sizeDp: Int) {
        if (start < 0 || count <= 0 || start >= items.size) return
        val urls = ArrayList<String>(count)
        val end = (start + count).coerceAtMost(items.size)
        for (index in start until end) {
            items[index].logoUrl?.takeIf { it.isNotBlank() }?.let { urls.add(it) }
        }
        val px = (sizeDp * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)
        prefetchLogos(context, urls, px)
    }

    fun refreshLogos(first: Int, last: Int) {
        scrolling = false
        deferPhoneExtras = false
        if (first < 0 || last < first || first >= items.size) return
        val end = last.coerceAtMost(items.lastIndex)
        notifyItemRangeChanged(first, end - first + 1, PAYLOAD_LOGO)
    }

    override fun getItemViewType(position: Int): Int = if (posterMode) VIEW_POSTER else VIEW_ROW

    private fun holderMatchesMode(holder: Holder): Boolean =
        if (posterMode) holder is PosterHolder else holder is RowHolder

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_POSTER) {
            PosterHolder(ItemPosterBinding.inflate(inflater, parent, false))
        } else {
            RowHolder(ItemChannelBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val row = holder as? Holder ?: return
        if (!holderMatchesMode(row)) return
        row.bind(items[position], position, full = true)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        val row = holder as? Holder ?: return
        if (!holderMatchesMode(row)) return
        when {
            payloads.contains(PAYLOAD_PLAYING) -> (row as? RowHolder)?.bindPlaying(items[position])
            payloads.contains(PAYLOAD_EPG) -> row.bindEpg(items[position])
            payloads.contains(PAYLOAD_FAVORITE) -> row.bindFavorite(items[position])
            payloads.contains(PAYLOAD_LOGO) -> row.bindLogo(items[position])
            payloads.contains(PAYLOAD_GUIDE_FOCUS) -> (row as? RowHolder)?.bindGuideHighlight(items[position])
            else -> super.onBindViewHolder(holder, position, payloads)
        }
    }

    override fun getItemCount(): Int = items.size

    override fun getItemId(position: Int): Long =
        if (position in stableIds.indices) stableIds[position] else RecyclerView.NO_ID

    abstract inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        abstract fun bind(item: Channel, position: Int, full: Boolean)
        abstract fun bindLogo(item: Channel)
        abstract fun bindFavorite(item: Channel)
        abstract fun bindEpg(item: Channel)
    }

    inner class PosterHolder(private val binding: ItemPosterBinding) : Holder(binding.root) {
        private var heightPosted = false

        init {
            binding.name.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
            binding.group.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
            binding.logo.clipToOutline = true
            binding.logo.outlineProvider = ViewOutlineProvider.BACKGROUND
            binding.logo.scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
            binding.playTarget.isFocusable = true
            binding.playTarget.isFocusableInTouchMode = true
        }

        private fun syncPosterHeight() {
            val frame = binding.logo.parent as? View ?: return
            val width = binding.root.width
            if (width > 0) {
                val height = (width * 120f / 84f).toInt().coerceAtLeast(width)
                val lp = frame.layoutParams
                if (lp != null && lp.height != height) {
                    lp.height = height
                    frame.layoutParams = lp
                }
            } else if (!heightPosted) {
                heightPosted = true
                binding.root.post {
                    heightPosted = false
                    val w = binding.root.width
                    if (w <= 0) return@post
                    val f = binding.logo.parent as? View ?: return@post
                    val height = (w * 120f / 84f).toInt().coerceAtLeast(w)
                    val lp = f.layoutParams
                    if (lp != null && lp.height != height) {
                        lp.height = height
                        f.layoutParams = lp
                    }
                }
            }
        }

        override fun bind(item: Channel, position: Int, full: Boolean) {
            val params = binding.root.layoutParams
            if (params != null && params.width != ViewGroup.LayoutParams.MATCH_PARENT) {
                params.width = ViewGroup.LayoutParams.MATCH_PARENT
                binding.root.layoutParams = params
            }
            syncPosterHeight()
            binding.name.text = displayName(item)
            val sub = posterMeta(item)?.substringBefore(" · ")?.trim().orEmpty()
            binding.group.text = sub
            binding.group.visibility = if (sub.isBlank()) View.GONE else View.VISIBLE

            bindLogo(item)
            bindPosterChrome(item)
            bindFavorite(item)

            binding.btnPosterWatched.setOnClickListener { onWatched(item) }
            binding.btnPosterFavorite.setOnClickListener { onFavorite(item) }
            binding.btnPosterMore.setOnClickListener {
                if (onLongClick(item)) return@setOnClickListener
            }

            val touch = DeviceForm.isTouchPrimary(binding.root.context)
            binding.playTarget.setOnClickListener {
                if (touch) Haptics.tick(binding.playTarget)
                onClick(item)
            }
            binding.playTarget.setOnLongClickListener { onLongClick(item) }
            binding.playTarget.setOnFocusChangeListener { _, hasFocus ->
                binding.posterHoverOverlay.visibility = if (touch && hasFocus) View.VISIBLE else View.GONE
                if (!touch) FocusMotion.animate(binding.playTarget, hasFocus)
                if (hasFocus) onFocused(item)
            }
        }

        private fun bindPosterChrome(item: Channel) {
            val rating = posterRating(item)
            if (!rating.isNullOrBlank()) {
                binding.ratingBadge.text = rating.replace("★", "").trim()
                binding.ratingBadge.visibility = View.VISIBLE
            } else {
                binding.ratingBadge.visibility = View.GONE
            }
            binding.posterMeta.visibility = View.GONE
            val progress = continueProgress(item)
            if (progress == null || progress <= 0) {
                binding.watchProgress.visibility = View.GONE
            } else {
                binding.watchProgress.progress = progress.coerceIn(1, 1000)
                binding.watchProgress.visibility = View.VISIBLE
            }
        }

        override fun bindLogo(item: Channel) {
            loadLogo(binding.logo, item.logoUrl, 360, poster = true, cornerPx = 0f)
        }

        override fun bindFavorite(item: Channel) {
            binding.btnPosterFavorite.setImageResource(
                if (isFavorite(item)) R.drawable.ic_heart_filled else R.drawable.ic_heart_outline
            )
        }

        override fun bindEpg(item: Channel) {
            val sub = posterMeta(item)?.substringBefore(" · ")?.trim().orEmpty()
            binding.group.text = sub
            binding.group.visibility = if (sub.isBlank()) View.GONE else View.VISIBLE
            bindPosterChrome(item)
        }
    }

    inner class RowHolder(private val binding: ItemChannelBinding) : Holder(binding.root) {
        private var boundItem: Channel? = null
        private var lastRowStyleKey: Int = Int.MIN_VALUE

        init {
            val ctx = binding.root.context
            val touch = isTouch(ctx)
            binding.playTarget.setOnClickListener {
                val item = boundItem ?: return@setOnClickListener
                if (touch) Haptics.tick(binding.playTarget)
                onClick(item)
            }
            binding.playTarget.setOnLongClickListener {
                val item = boundItem ?: return@setOnLongClickListener false
                if (touch) Haptics.tick(binding.playTarget)
                onLongClick(item)
            }
            binding.playTarget.setOnFocusChangeListener { _, hasFocus ->
                val item = boundItem ?: return@setOnFocusChangeListener
                if (!touch && (plainRows || guideRowsFocusable)) FocusMotion.animate(binding.playTarget, hasFocus)
                if (hasFocus) onFocused(item)
            }
            binding.favorite.setOnClickListener {
                val item = boundItem ?: return@setOnClickListener
                Haptics.tick(binding.favorite)
                onFavorite(item)
            }
        }

        override fun bind(item: Channel, position: Int, full: Boolean) {
            boundItem = item
            if (full && plainRows) {
                bindPlain(item, position)
                return
            }
            if (full) {
                val ctx = binding.root.context
                val touch = isTouch(ctx)
                val phoneCard = touch && DeviceForm.isCompact(ctx)
                val inSideBySideGuide = guideRowHeight > 0 && !phoneCard
                val portraitCard = phoneCard && DeviceForm.isPortrait(ctx)
                val styleKey = (if (inSideBySideGuide) 1 else 0) or
                    (if (phoneCard) 2 else 0) or
                    (if (portraitCard) 4 else 0) or
                    (guideRowHeight shl 4)
                if (lastRowStyleKey != styleKey) {
                    lastRowStyleKey = styleKey
                    binding.logo.visibility = View.VISIBLE
                    val params = binding.root.layoutParams
                    if (params != null) {
                        val targetHeight = if (inSideBySideGuide) guideRowHeight else ViewGroup.LayoutParams.WRAP_CONTENT
                        if (params.width != ViewGroup.LayoutParams.MATCH_PARENT || params.height != targetHeight) {
                            params.width = ViewGroup.LayoutParams.MATCH_PARENT
                            params.height = targetHeight
                            binding.root.layoutParams = params
                        }
                    }
                    binding.root.minimumHeight = if (inSideBySideGuide) guideRowHeight else 0
                    val playLp = binding.playTarget.layoutParams
                    if (playLp != null) {
                        val playHeight = if (phoneCard) {
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        } else {
                            ViewGroup.LayoutParams.MATCH_PARENT
                        }
                        if (playLp.height != playHeight) {
                            playLp.height = playHeight
                            binding.playTarget.layoutParams = playLp
                        }
                    }
                    binding.number.visibility = View.VISIBLE
                    binding.logo.background = null
                    binding.logo.setPadding(0, 0, 0, 0)
                    binding.name.maxLines = if (phoneCard && !inSideBySideGuide) 2 else 1
                    binding.epgNow.maxLines = if (phoneCard) 2 else 1
                    binding.epgNext.maxLines = if (phoneCard) 2 else 1
                    binding.name.textSize = if (phoneCard) 16f else if (inSideBySideGuide) 14f else 15f
                    binding.group.visibility = View.GONE
                    binding.country.visibility = View.GONE
                    hideActions()
                    val density = binding.root.resources.displayMetrics.density
                    val padV = if (phoneCard) ((if (portraitCard) 12 else 10) * density).toInt() else 0
                    val padH = ((if (phoneCard) 12 else 6) * density).toInt()
                    if (binding.playTarget.paddingLeft != padH || binding.playTarget.paddingTop != padV) {
                        binding.playTarget.setPadding(padH, padV, padH, padV)
                    }
                    val rootPadH = if (phoneCard) padH else 0
                    val rootPadV = if (phoneCard) (4 * density).toInt() else 0
                    if (binding.root.paddingLeft != rootPadH || binding.root.paddingTop != rootPadV) {
                        binding.root.setPadding(rootPadH, rootPadV, rootPadH, rootPadV)
                    }
                    val logo = ((if (phoneCard) 40 else if (inSideBySideGuide) (if (touch) 20 else 18) else 24) * density).toInt()
                    val logoLp = binding.logo.layoutParams
                    if (logoLp != null && (logoLp.width != logo || logoLp.height != logo)) {
                        logoLp.width = logo
                        logoLp.height = logo
                        binding.logo.layoutParams = logoLp
                    }
                    if (touch && !inSideBySideGuide) {
                        binding.favorite.visibility = View.VISIBLE
                        binding.favorite.isFocusable = false
                        binding.favorite.isFocusableInTouchMode = false
                    }
                }
                binding.number.text = (position + 1).toString()
                binding.name.text = com.olympus.iptv.data.NameStrip.shown(item.name, item.groupTitle)
                val badge = if (inSideBySideGuide) null else qualityBadgeFor(item.name)
                if (badge == null) {
                    if (binding.qualityBadge.visibility != View.GONE) binding.qualityBadge.visibility = View.GONE
                } else {
                    binding.qualityBadge.text = badge
                    if (binding.qualityBadge.visibility != View.VISIBLE) binding.qualityBadge.visibility = View.VISIBLE
                }
                if (binding.catchupBadge.visibility != View.GONE) binding.catchupBadge.visibility = View.GONE
                val targetAlpha = if (unhealthy(item)) 0.45f else 1f
                if (binding.root.alpha != targetAlpha) binding.root.alpha = targetAlpha
                bindLogo(item)
                bindEpg(item)
                bindGuideHighlight(item, position)
                if (touch && !inSideBySideGuide) bindFavorite(item)
                com.olympus.iptv.ui.LiveBars.show(binding.liveBars, item.id == playingId)
                if (binding.playTarget.isFocusable != guideRowsFocusable) {
                    binding.playTarget.isFocusable = guideRowsFocusable
                    binding.playTarget.isFocusableInTouchMode = guideRowsFocusable
                }
            }
        }

        private fun bindPlain(item: Channel, position: Int) {
            if (lastRowStyleKey != -1) {
                lastRowStyleKey = -1
                val density = binding.root.resources.displayMetrics.density
                val params = binding.root.layoutParams
                if (params != null && (params.width != ViewGroup.LayoutParams.MATCH_PARENT || params.height != ViewGroup.LayoutParams.WRAP_CONTENT)) {
                    params.width = ViewGroup.LayoutParams.MATCH_PARENT
                    params.height = ViewGroup.LayoutParams.WRAP_CONTENT
                    binding.root.layoutParams = params
                }
                val row = (48 * density).toInt()
                if (binding.root.minimumHeight != row) binding.root.minimumHeight = row
                binding.logo.visibility = View.GONE
                binding.liveBars.visibility = View.GONE
                binding.qualityBadge.visibility = View.GONE
                binding.catchupBadge.visibility = View.GONE
                binding.group.visibility = View.GONE
                binding.country.visibility = View.GONE
                binding.epgNow.visibility = View.GONE
                binding.epgProgress.visibility = View.GONE
                binding.epgNext.visibility = View.GONE
                hideActions()
                binding.name.maxLines = 1
                binding.name.textSize = 16f
                val pad = (12 * density).toInt()
                binding.playTarget.setPadding(pad, pad, pad, pad)
                binding.root.setPadding(0, 0, 0, 0)
                binding.playTarget.isFocusable = true
                binding.playTarget.isFocusableInTouchMode = true
            }
            val targetAlpha = if (unhealthy(item)) 0.45f else 1f
            if (binding.root.alpha != targetAlpha) binding.root.alpha = targetAlpha
            val live = item.kind == ContentKind.LIVE && item.seriesId.isNullOrBlank()
            binding.number.visibility = if (live) View.VISIBLE else View.GONE
            if (live) binding.number.text = (position + 1).toString()
            binding.name.text = com.olympus.iptv.data.NameStrip.shown(item.name, item.groupTitle)
            bindGuideHighlight(item, position)
        }

        fun bindPlaying(item: Channel) {
            if (plainRows) {
                binding.liveBars.visibility = View.GONE
                return
            }
            com.olympus.iptv.ui.LiveBars.show(binding.liveBars, item.id == playingId)
        }

        fun bindGuideHighlight(item: Channel, position: Int = bindingAdapterPosition) {
            val ctx = binding.root.context
            val phoneCard = isTouch(ctx) && DeviceForm.isCompact(ctx)
            val inSideBySideGuide = guideRowHeight > 0 && !phoneCard
            val active = !guideRowsFocusable && item.id == focusedId
            binding.number.setTextColor(if (active) accentColor(ctx) else secondaryColor(ctx))
            binding.name.setTextColor(if (active) accentColor(ctx) else primaryColor(ctx))
            if (phoneCard) {
                binding.root.background = null
                binding.playTarget.setBackgroundResource(R.drawable.bg_focusable)
            } else {
                val band = if (inSideBySideGuide && position >= 0 && position % 2 == 1) {
                    0x0FFFFFFF
                } else {
                    android.graphics.Color.TRANSPARENT
                }
                binding.root.setBackgroundColor(band)
                if (binding.playTarget.background != null) binding.playTarget.background = null
            }
        }

        private fun hideActions() {
            binding.favorite.visibility = View.GONE
            binding.record.visibility = View.GONE
            binding.moveUp.visibility = View.GONE
            binding.moveDown.visibility = View.GONE
            binding.favorite.isFocusable = false
            binding.record.isFocusable = false
            binding.moveUp.isFocusable = false
            binding.moveDown.isFocusable = false
        }

        override fun bindLogo(item: Channel) {
            if (plainRows) {
                binding.logo.visibility = View.GONE
                return
            }
            binding.logo.visibility = View.VISIBLE
            loadLogo(binding.logo, item.logoUrl, 24)
        }

        override fun bindFavorite(item: Channel) {
            val saved = isFavorite(item)
            binding.favorite.setImageResource(if (saved) R.drawable.ic_star else R.drawable.ic_star_outline)
            val context = binding.root.context
            val tint = if (saved) {
                accentTint ?: android.content.res.ColorStateList.valueOf(context.getColor(R.color.accent)).also { accentTint = it }
            } else {
                mutedTint ?: android.content.res.ColorStateList.valueOf(context.getColor(R.color.text_secondary)).also { mutedTint = it }
            }
            binding.favorite.imageTintList = tint
        }

        override fun bindEpg(item: Channel) {
            if (plainRows) {
                binding.epgNow.visibility = View.GONE
                binding.epgProgress.visibility = View.GONE
                binding.epgNext.visibility = View.GONE
                return
            }
            if (deferPhoneExtras) {
                binding.epgNow.visibility = View.GONE
                binding.epgProgress.visibility = View.GONE
                binding.epgNext.visibility = View.GONE
                return
            }
            val context = binding.root.context

            val phoneCard = DeviceForm.isTouchPrimary(context) && DeviceForm.isCompact(context)
            if ((!phoneCard && guideRowHeight > 0) || item.kind != ContentKind.LIVE || !item.seriesId.isNullOrBlank()) {
                binding.epgNow.visibility = View.GONE
                binding.epgProgress.visibility = View.GONE
                binding.epgNext.visibility = View.GONE
                return
            }
            val info = epgProvider(item)
            val now = info?.now
            val upcoming = info?.next
            val line = when {
                now != null -> {
                    val shown = com.olympus.iptv.playlist.TwentyFourSeven.displayTitle(
                        item,
                        now.guideTitle.ifBlank { now.title }
                    )
                    if (shown.isBlank()) info.nowLine() else "${now.timeRangeLabel()}  $shown"
                }
                upcoming != null -> {
                    val shown = com.olympus.iptv.playlist.TwentyFourSeven.displayTitle(
                        item,
                        upcoming.guideTitle.ifBlank { upcoming.title }
                    )
                    "${upcoming.timeRangeLabel()}  $shown"
                }
                info != null -> context.getString(R.string.epg_none)
                else -> ""
            }
            if (line.isNotBlank()) {
                binding.epgNow.text = line
                binding.epgNow.visibility = View.VISIBLE
            } else {
                binding.epgNow.visibility = View.GONE
            }
            val card = DeviceForm.isTouchPrimary(context) && DeviceForm.isCompact(context)
            if (card && now != null && now.endMillis > now.startMillis) {
                val span = now.endMillis - now.startMillis
                val fraction = ((System.currentTimeMillis() - now.startMillis) * 1000L / span).toInt()
                binding.epgProgress.progress = fraction.coerceIn(0, 1000)
                binding.epgProgress.visibility = View.VISIBLE
            } else {
                binding.epgProgress.visibility = View.GONE
            }
            val next = if (card && now != null && upcoming != null) {
                val shown = com.olympus.iptv.playlist.TwentyFourSeven.displayTitle(
                    item,
                    upcoming.guideTitle.ifBlank { upcoming.title }
                )
                "Next: ${upcoming.timeRangeLabel()}  $shown"
            } else {
                ""
            }
            if (next.isNotBlank()) {
                binding.epgNext.text = next
                binding.epgNext.visibility = View.VISIBLE
            } else {
                binding.epgNext.visibility = View.GONE
            }
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        super.onViewRecycled(holder)
        val logo = holder.itemView.findViewById<android.widget.ImageView>(R.id.logo) ?: return
        logo.setTag(R.id.logo, null)
        logo.dispose()
    }

    private fun loadLogo(
        view: android.widget.ImageView,
        url: String?,
        sizeDp: Int,
        poster: Boolean = false,
        cornerPx: Float = 0f
    ) {
        val key = url.orEmpty()
        if (key.isBlank()) {
            view.setTag(R.id.logo, null)
            view.setImageResource(R.drawable.ic_channel_placeholder)
            return
        }
        if (view.getTag(R.id.logo) == key && view.drawable != null) return
        if ((scrolling || deferPhoneExtras) && !poster) {
            view.setTag(R.id.logo, null)
            view.setImageResource(R.drawable.ic_channel_placeholder)
            return
        }
        view.setTag(R.id.logo, key)
        view.scaleType = if (poster) android.widget.ImageView.ScaleType.CENTER_CROP else android.widget.ImageView.ScaleType.FIT_CENTER
        val px = logoPx(view, sizeDp).let { size ->
            if (poster && DeviceForm.powerSave(view.context)) size.coerceAtMost(320) else size
        }
        view.load(key) {
            channelLogo(px)
            if (poster && cornerPx > 0f) transformations(RoundedCornersTransformation(cornerPx))
            placeholder(R.drawable.ic_channel_placeholder)
            error(R.drawable.ic_channel_placeholder)
        }
    }

    companion object {
        private const val VIEW_ROW = 0
        private const val VIEW_POSTER = 1
        internal const val PAYLOAD_EPG = "epg"
        private const val PAYLOAD_FAVORITE = "favorite"
        private const val PAYLOAD_LOGO = "logo"
        private const val PAYLOAD_GUIDE_FOCUS = "guide_focus"
        private const val PAYLOAD_PLAYING = "playing"

        private fun logoPx(view: android.view.View, dp: Int): Int {
            val fromDp = (dp * view.resources.displayMetrics.density).toInt().coerceAtLeast(1)
            val measured = maxOf(view.width, view.height)
            return if (measured > 0) minOf(fromDp, measured) else fromDp
        }
    }

    private fun qualityBadgeFor(rawName: String): String? {
        val upper = rawName.uppercase()
        return when {
            "4K" in upper || "2160P" in upper || "UHD" in upper -> "4K"
            "1080P" in upper || "FHD" in upper -> "FHD"
            "60FPS" in upper -> "60FPS"
            else -> null
        }
    }

    private fun displayName(item: Channel): String = com.olympus.iptv.data.NameStrip.shown(item.name, item.groupTitle)
}
