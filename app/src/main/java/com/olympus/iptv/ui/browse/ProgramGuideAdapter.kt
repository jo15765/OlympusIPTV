package com.olympus.iptv.ui.browse

import android.content.Context
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.olympus.iptv.R
import com.olympus.iptv.data.Channel
import com.olympus.iptv.data.ContentKind
import com.olympus.iptv.data.EpgProgram
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

class ProgramGuideAdapter(
    context: Context,
    private val onPlay: (Channel, EpgProgram?) -> Unit,
    private val onScroll: (Int) -> Unit,
    private val onFocus: (Channel, EpgProgram?) -> Unit = { _, _ -> },
    private val onHold: (Channel, EpgProgram?) -> Unit = { _, _ -> }
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    data class Slot(val row: Int, val column: Int)

    private val density = context.resources.displayMetrics.density
    private val panel = context.getColor(R.color.bg_panel)
    private val focus = context.getColor(R.color.focus)
    private val ink = context.getColor(R.color.bg)
    private val primary = context.getColor(R.color.text_primary)
    private val secondary = context.getColor(R.color.text_secondary)
    private val channels = mutableListOf<Channel>()
    private val indexById = HashMap<String, Int>()
    private var stableIds = LongArray(0)
    private val programs = HashMap<String, List<EpgProgram>>()
    private val slotMs = 30L * 60L * 1000L
    private val hourMs = 60L * 60L * 1000L
    private val appContext = context.applicationContext
    @Volatile private var proPlayback = com.olympus.iptv.data.ProFeatureStore.playback(appContext)
    private val proWatcher: (com.olympus.iptv.data.ProState) -> Unit = { state ->
        proPlayback = state.playback
    }

    init {
        setHasStableIds(true)
    }

    private var host: RecyclerView? = null

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        host = recyclerView
        proPlayback = com.olympus.iptv.data.ProFeatureStore.playback(appContext)
        com.olympus.iptv.data.ProFeatureStore.watch(proWatcher)
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        if (host == recyclerView) host = null
        com.olympus.iptv.data.ProFeatureStore.unwatch(proWatcher)
    }

    private fun refreshAttachedRows() {
        val list = host ?: return
        if (list.isComputingLayout) {
            list.post { refreshAttachedRows() }
            return
        }
        for (index in 0 until list.childCount) {
            val holder = list.getChildViewHolder(list.getChildAt(index)) as? Holder ?: continue
            val position = holder.bindingAdapterPosition
            if (position in channels.indices) holder.bind(channels[position], position)
        }
    }

    private fun rebuildIndex() {
        indexById.clear()
        val ids = LongArray(channels.size)
        val seen = HashMap<String, Int>(channels.size)
        for (i in channels.indices) {
            val id = channels[i].id
            indexById.putIfAbsent(id, i)
            val copies = seen[id] ?: 0
            seen[id] = copies + 1
            ids[i] = occurrenceRowId(id, copies)
        }
        stableIds = ids
    }

    override fun getItemId(position: Int): Long =
        if (position in stableIds.indices) stableIds[position] else RecyclerView.NO_ID

    var slotPx = dp(240)
        private set

    fun setViewportWidth(widthPx: Int): Boolean {
        if (widthPx <= 0) return false
        val next = (widthPx / 4).coerceAtLeast(dp(120))
        if (next == slotPx) return false
        slotPx = next
        blockCache.clear()
        cellCache.clear()
        refreshAttachedRows()
        return true
    }
    var windowStart = 0L
        private set
    var windowEnd = 0L
        private set
    private val submitGeneration = AtomicInteger()
    var scrollX = 0
    var rowHeight = dp(52)
    private val labelPad = dp(12)
    private val labelMinVisible = dp(56)

    fun setWindow(start: Long, end: Long): Boolean {
        if (windowStart == start && windowEnd == end) return false
        windowStart = start
        windowEnd = end
        blockCache.clear()
        cellCache.clear()
        refreshAttachedRows()
        return true
    }

    fun submit(list: List<Channel>) {
        if (list.isEmpty()) {
            val old = channels.size
            channels.clear()
            indexById.clear()
            stableIds = LongArray(0)
            if (old > 0) notifyItemRangeRemoved(0, old)
            return
        }
        if (channels.isEmpty()) {
            channels.addAll(list)
            rebuildIndex()
            notifyItemRangeInserted(0, list.size)
            return
        }
        var shared = 0
        val limit = minOf(channels.size, list.size)
        while (shared < limit && channels[shared].id == list[shared].id) shared += 1
        if (shared == channels.size && shared == list.size) {
            var dirty = false
            for (index in 0 until shared) {
                if (channels[index] != list[index]) {
                    channels[index] = list[index]
                    dirty = true
                }
            }
            if (dirty) notifyItemRangeChanged(0, shared)
            return
        }
        if (shared == channels.size && list.size > channels.size) {
            val added = list.subList(shared, list.size)
            channels.addAll(added)
            rebuildIndex()
            notifyItemRangeInserted(shared, added.size)
            return
        }
        if (shared == list.size && channels.size > list.size) {
            val removed = channels.size - list.size
            for (index in 0 until shared) channels[index] = list[index]
            channels.subList(shared, channels.size).clear()
            rebuildIndex()
            notifyItemRangeRemoved(shared, removed)
            if (shared > 0) notifyItemRangeChanged(0, shared)
            return
        }
        val old = channels.toList()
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
            payload = { left, right -> if (left.name == right.name && left.logoUrl == right.logoUrl) "epg" else null }
        ) { diff, rows ->
            channels.clear()
            channels.addAll(rows)
            rebuildIndex()
            diff.dispatchUpdatesTo(this)
        }
    }

    fun channelAt(index: Int): Channel? = channels.getOrNull(index)

    fun programsFor(id: String): List<EpgProgram>? = if (id in programs) programs[id] else null

    fun forget(ids: Collection<String>) {
        if (ids.isEmpty()) return
        for (id in ids) programs.remove(id)
        blockCache.clear()
        cellCache.clear()
    }

    fun programAt(channelId: String, column: Int): EpgProgram? {
        val channel = indexById[channelId]?.let { channels.getOrNull(it) } ?: return null
        val shown = cachedBlocks(channel, programs[channelId]).getOrNull(column)?.program ?: return null
        return programs[channelId].orEmpty().firstOrNull { program ->
            program.title == shown.title &&
                program.startMillis < shown.endMillis &&
                program.endMillis > shown.startMillis
        } ?: shown
    }

    fun put(id: String, list: List<EpgProgram>) {
        programs[id] = list
    }

    /** Redraw only the rows whose listings just changed. */
    fun redrawChannels(ids: Collection<String>) {
        if (ids.isEmpty() || channels.isEmpty()) return
        val listView = host
        val redraw = Runnable {
            for (id in ids) {
                val index = indexById[id] ?: continue
                notifyItemChanged(index, PAYLOAD_EPG)
            }
        }
        if (listView != null && listView.isComputingLayout) listView.post(redraw) else redraw.run()
    }

    fun columnAt(channel: Channel, time: Long): Int {
        val blocks = cachedBlocks(channel, programs[channel.id])
        val index = blocks.indexOfFirst { time >= it.program.startMillis && time < it.program.endMillis }
        return if (index >= 0) index else 0
    }

    fun columnCount(channel: Channel?): Int {
        if (channel == null) return 0
        val blocks = cachedBlocks(channel, programs[channel.id])
        return if (blocks.isEmpty()) 1 else blocks.size
    }

    fun pxFor(time: Long): Int {
        if (windowEnd <= windowStart) return 0
        return ((time - windowStart) * slotPx / slotMs).toInt()
    }

    fun timelineWidth(): Int {
        val span = (windowEnd - windowStart).coerceAtLeast(slotMs)
        return (span * slotPx / slotMs).toInt().coerceAtLeast(slotPx)
    }

    fun refreshLabelShift(list: RecyclerView): Boolean {
        for (index in 0 until list.childCount) {
            val row = list.getChildAt(index) as? ProgramRowView ?: continue
            if (row.scrollX != scrollX) row.scrollTo(scrollX, 0)
        }
        return false
    }

    override fun getItemCount(): Int = channels.size

    override fun getItemViewType(position: Int): Int = VIEW_PROGRAM

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val view = ProgramRowView(parent.context)
        view.id = R.id.programTrack
        view.layoutParams = RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            rowHeight
        )
        view.onPlay = onPlay
        view.onHold = onHold
        view.onFocused = onFocus
        view.onReveal = onScroll
        return Holder(view)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val row = holder as? Holder ?: return
        row.bind(channels[position], position)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) {
            onBindViewHolder(holder, position)
            return
        }
        val row = holder as? Holder ?: return
        if (position in channels.indices) row.bindPrograms(channels[position], position)
    }

    private fun dp(value: Int): Int = (value * density).toInt()

    private val cacheLock = Any()
    private val blockCacheCap = if (com.olympus.iptv.ui.DeviceForm.isLowRam(context)) 36 else 80
    private val blockCache = object : LinkedHashMap<String, List<Block>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Block>>?) = size > blockCacheCap
    }
    private val cellCache = object : LinkedHashMap<String, List<ProgramRowView.Cell>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<ProgramRowView.Cell>>?) = size > blockCacheCap
    }

    private fun cachedBlocks(channel: Channel, loaded: List<EpgProgram>?): List<Block> {
        val offsetMin = proPlayback.epgOffsetMinutes
        val key = buildString {
            append(channel.id)
            append(':')
            append(windowStart)
            append(':')
            append(windowEnd)
            append(':')
            append(offsetMin)
            append(':')
            append(loaded?.size ?: -1)
            append(':')
            append(loaded?.firstOrNull()?.startMillis ?: 0L)
            append(':')
            append(loaded?.lastOrNull()?.endMillis ?: 0L)
        }
        synchronized(cacheLock) { blockCache[key] }?.let { return it }
        val built = guideBlocks(channel, loaded, offsetMin)
        synchronized(cacheLock) { blockCache[key] = built }
        return built
    }

    private fun guideBlocks(channel: Channel, loaded: List<EpgProgram>?, proEpgOffsetMinutes: Int = 0): List<Block> {
        if (channel.kind != ContentKind.LIVE || windowEnd <= windowStart) return emptyList()
        val eventNamed = com.olympus.iptv.data.NameStrip.inspect(
            channel.name,
            channel.groupTitle,
            channel.epgChannelId
        ).isEventSlot && !com.olympus.iptv.data.NameStrip.isBlankListing(channel.name)
        val bingeHint = com.olympus.iptv.playlist.TwentyFourSeven.is247(channel.name, channel.groupTitle)
        if (loaded == null && !eventNamed && !bingeHint) return emptyList()
        val source = loaded.orEmpty()
        val name = com.olympus.iptv.data.NameStrip.shown(channel.name, channel.groupTitle).trim()
        if (name.isEmpty()) return emptyList()
        val shiftMs = proEpgOffsetMinutes * 60_000L
        val clipped = ArrayList<EpgProgram>(source.size)
        for (program in source) {
            val pStart = if (shiftMs == 0L) program.startMillis else program.startMillis + shiftMs
            val pEnd = if (shiftMs == 0L) program.endMillis else program.endMillis + shiftMs
            if (pEnd <= windowStart || pStart >= windowEnd) continue
            val start = pStart.coerceAtLeast(windowStart)
            val end = pEnd.coerceAtMost(windowEnd)
            if (end > start) clipped.add(program.copy(startMillis = start, endMillis = end))
        }
        clipped.sortBy { it.startMillis }
        val eventSlot = com.olympus.iptv.data.NameStrip.inspect(
            channel.name,
            channel.groupTitle,
            channel.epgChannelId
        ).isEventSlot
        val binge = bingeHint
        val fillerOnly = clipped.isEmpty() || clipped.all { binge.not() && isChannelFiller(it.title, channel, name) }
        val segments = if (fillerOnly) {
            when {
                eventSlot -> hourSlices(name, windowStart, windowEnd)
                binge -> hourSlices(
                    com.olympus.iptv.playlist.TwentyFourSeven.listingTitle(channel.name),
                    windowStart,
                    windowEnd
                )
                else -> emptyList()
            }
        } else {
            val out = ArrayList<EpgProgram>()
            var cursor = windowStart
            for (program in clipped) {
                if (program.startMillis > cursor) {
                    out.addAll(gapSlices(eventSlot, name, cursor, program.startMillis))
                }
                val start = program.startMillis.coerceAtLeast(cursor)
                if (program.endMillis > start) {
                    if (!binge && isChannelFiller(program.title, channel, name)) {
                        out.addAll(gapSlices(eventSlot, name, start, program.endMillis))
                    } else {
                        out.add(program.copy(startMillis = start))
                    }
                    cursor = maxOf(cursor, program.endMillis)
                }
            }
            if (cursor < windowEnd) out.addAll(gapSlices(eventSlot, name, cursor, windowEnd))
            out
        }
        val gap = dp(6)
        return segments.map { program ->
            val left = pxFor(program.startMillis)
            val right = pxFor(program.endMillis)
            Block(program, left, (right - left - gap).coerceAtLeast(1))
        }
    }

    private fun gapSlices(eventSlot: Boolean, channelName: String, from: Long, to: Long): List<EpgProgram> {
        if (to <= from) return emptyList()
        val title = if (eventSlot) channelName else appContext.getString(R.string.epg_none)
        return hourSlices(title, from, to)
    }

    private fun hourSlices(title: String, from: Long, to: Long): List<EpgProgram> {
        if (to <= from) return emptyList()
        val out = ArrayList<EpgProgram>()
        var cursor = from
        while (cursor < to) {
            var next = minOf(cursor + hourMs, to)
            if (to - next in 1 until hourMs / 4) next = to
            out.add(EpgProgram(title, cursor, next))
            cursor = next
        }
        return out
    }

    private fun isChannelFiller(
        title: String,
        channel: Channel,
        channelName: String = com.olympus.iptv.data.NameStrip.shown(channel.name, channel.groupTitle).trim(),
        channelWords: List<String>? = null
    ): Boolean {
        if (com.olympus.iptv.playlist.ShowGuide.isEpisode(title)) return false
        if (com.olympus.iptv.data.NameStrip.isSeriesTitle(title, channel.name, channel.groupTitle)) return false
        if (com.olympus.iptv.data.NameStrip.isBlankListing(title)) return true
        val program = normalize(title)
        if (program.isEmpty() || program in emptyGuide) return true
        val words = channelWords ?: normalize(channelName).split(' ').filter { it.length > 1 }
        if (words.isEmpty()) return false
        val programWords = program.split(' ').filter { it.length > 1 && it !in fillerWords }
        if (programWords.isEmpty()) return true
        return programWords.all { word -> word in words }
    }

    private fun normalize(value: String): String =
        value.lowercase(Locale.US).replace(wordBreaks, " ").trim()

    private fun cellsFor(channel: Channel): List<ProgramRowView.Cell> {
        val playback = proPlayback
        val loaded = programs[channel.id]
        val key = buildString {
            append(channel.id)
            append(':')
            append(channel.name.hashCode())
            append(':')
            append(windowStart)
            append(':')
            append(windowEnd)
            append(':')
            append(slotPx)
            append(':')
            append(playback.epgOffsetMinutes)
            append(':')
            append(if (playback.spoilerFreeSports) 1 else 0)
            append(':')
            append(System.currentTimeMillis() / 60_000L)
            append(':')
            append(System.identityHashCode(loaded))
            append(':')
            append(loaded?.size ?: -1)
            append(':')
            append(loaded?.firstOrNull()?.startMillis ?: 0L)
            append(':')
            append(loaded?.lastOrNull()?.endMillis ?: 0L)
        }
        synchronized(cacheLock) { cellCache[key] }?.let { return it }
        val built = buildCells(channel, loaded, playback.spoilerFreeSports)
        synchronized(cacheLock) { cellCache[key] = built }
        return built
    }

    fun warmCells(channels: List<Channel>) {
        for (channel in channels) cellsFor(channel)
    }

    private fun buildCells(
        channel: Channel,
        loaded: List<EpgProgram>?,
        maskSports: Boolean
    ): List<ProgramRowView.Cell> {
        val blocks = cachedBlocks(channel, loaded)
        if (blocks.isEmpty()) {
            val fallback = com.olympus.iptv.playlist.TwentyFourSeven.fallbackProgram(
                channel.name,
                channel.groupTitle
            )?.title
            return listOf(
                ProgramRowView.Cell(
                    title = fallback ?: appContext.getString(R.string.epg_none),
                    left = 0,
                    width = timelineWidth(),
                    kind = EpgKind.OTHER,
                    channel = channel,
                    program = null
                )
            )
        }
        val channelName = com.olympus.iptv.data.NameStrip.shown(channel.name, channel.groupTitle)
        val channelWords = normalize(channelName.trim()).split(' ').filter { it.length > 1 }
        val now = System.currentTimeMillis()
        val episode = com.olympus.iptv.playlist.ShowGuide.airingEpisode(channel.name)
        val catchupCapable = channel.supportsCatchup()
        return blocks.map { block ->
            val rawTitle = com.olympus.iptv.playlist.TwentyFourSeven.displayTitle(
                channel,
                block.program.guideTitle.ifEmpty { block.program.title }
            )
            val masked = com.olympus.iptv.data.ProFilters.maskSportsSpoilers(rawTitle, maskSports)
            val shown = sportsTitle(masked, channel, block.program)
            val onNow = now >= block.program.startMillis && now < block.program.endMillis
            val listingIsChannel = rawTitle.equals(channel.name, ignoreCase = true) ||
                rawTitle.equals(channelName, ignoreCase = true)
            val body = if (onNow && episode != null && (listingIsChannel || !com.olympus.iptv.playlist.ShowGuide.isEpisode(rawTitle))) {
                episode
            } else {
                shown
            }
            val filler = isChannelFiller(block.program.title, channel, channelName.trim(), channelWords)
            val kind = if (filler) EpgKind.OTHER else EpgProgramStyle.kind(block.program, channel, now)
            val catchup = catchupCapable && block.program.endMillis < now
            val pill = EpgProgramStyle.pill(kind)
            val headline = if (!catchup && pill == null) {
                body
            } else {
                buildString(body.length + 12) {
                    if (catchup) append("\u21ba ")
                    append(body)
                    if (pill != null) append(" \u00b7 ").append(pill)
                }
            }
            ProgramRowView.Cell(headline, block.left, block.width, kind, channel, block.program)
        }
    }

    private fun sportsTitle(title: String, channel: Channel, program: EpgProgram?): String {
        val episodeLine = com.olympus.iptv.playlist.ShowGuide.isEpisode(title) ||
            title.contains(" · ")
        val clean = if (episodeLine) {
            title.trim(' ', '|', '-', '\u2013', '\u2014')
        } else {
            com.olympus.iptv.data.NameStrip.shown(title, channel.groupTitle)
                .trim(' ', ':', '|', '-', '\u2013', '\u2014')
                .ifBlank { title.trim(' ', ':', '|', '-', '\u2013', '\u2014') }
        }
        if (program == null) return clean
        if (program.guideTitle.isNotEmpty()) {
            val stripped = program.guideTitle.replace(LIVE_EVENT_PREFIX, "")
            if (com.olympus.iptv.playlist.ShowGuide.isEpisode(stripped) || stripped.contains(" · ")) {
                return stripped.trim(' ', '|', '-', '\u2013', '\u2014').ifBlank { stripped }
            }
            return com.olympus.iptv.data.NameStrip.shown(stripped, channel.groupTitle)
                .trim(' ', ':', '|', '-', '\u2013', '\u2014')
                .ifBlank { stripped.trim(' ', ':', '|', '-', '\u2013', '\u2014') }
        }
        return clean
    }

    inner class Holder(private val row: ProgramRowView) : RecyclerView.ViewHolder(row) {
        fun bind(channel: Channel, position: Int) {
            val params = itemView.layoutParams
            if (params != null && (params.height != rowHeight || itemView.minimumHeight != rowHeight)) {
                params.height = rowHeight
                itemView.minimumHeight = rowHeight
                itemView.layoutParams = params
            }
            row.striped = position % 2 == 1
            val cells = cellsFor(channel)
            val kept = (row.tag as? Slot)?.takeIf { row.hasFocus() && it.row == position }?.column
                ?: row.focusedColumn
            row.rowIndex = position
            row.cells = cells
            row.focusedColumn = kept.coerceIn(0, cells.lastIndex)
            row.tag = Slot(position, row.focusedColumn)
            if (row.scrollX != scrollX) row.scrollTo(scrollX, 0)
            row.invalidate()
        }

        fun bindPrograms(channel: Channel, position: Int) {
            val cells = cellsFor(channel)
            val kept = (row.tag as? Slot)?.takeIf { row.hasFocus() && it.row == position }?.column
                ?: row.focusedColumn
            val column = kept.coerceIn(0, cells.lastIndex)
            val same = row.cells == cells && row.focusedColumn == column && row.rowIndex == position
            row.rowIndex = position
            row.cells = cells
            row.focusedColumn = column
            row.tag = Slot(position, column)
            if (row.scrollX != scrollX) row.scrollTo(scrollX, 0)
            if (!same) row.invalidate()
        }
    }

    private data class Block(val program: EpgProgram, val left: Int, val width: Int)

    companion object {
        const val VIEW_PROGRAM = 20
        const val PAYLOAD_EPG = "epg"
        private val LIVE_EVENT_PREFIX = Regex("""(?i)^LIVE EVENT(?:\s*·\s*\d+m\s+left)?\s*(?:·\s*)?""")
        private val wordBreaks = Regex("[^a-z0-9]+")
        private val fillerWords = setOf(
            "programming", "program", "programs", "programmes", "programme",
            "tv", "channel", "live", "hd", "sd", "network", "feed"
        )
        private val emptyGuide = setOf(
            "no epg", "no epg data", "no data", "no information", "no info",
            "no program", "no programme", "no programs", "n a", "na", "tbd", "tba", "none"
        )
    }
}
