package com.olympus.iptv.playlist

import com.olympus.iptv.data.Channel
import com.olympus.iptv.data.ContentKind
import com.olympus.iptv.data.EpgNowNext
import com.olympus.iptv.data.EpgProgram
import com.olympus.iptv.data.PlaylistType
import com.olympus.iptv.data.SavedPlaylist
import com.olympus.iptv.ui.browse.EpgTiming
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import android.util.LruCache
import java.util.concurrent.ConcurrentHashMap

/**
 * A guide response much larger than the channels we asked for means the server sent its file
 * instead of those channels. Stop only when that file added no listings. A large file that
 * still contains new channels is not the end of the lineup.
 */
internal fun shelfRepeatedFile(delivered: Int, requested: Int, newIds: Int): Boolean =
    requested > 0 && delivered > requested + 8 && newIds <= 0

/** Ids we asked for that the guide did not return. Matching ignores case. */
internal fun unansweredGuideIds(asked: Collection<String>, returned: Set<String>): List<String> {
    if (asked.isEmpty()) return emptyList()
    val folded = HashSet<String>(returned.size * 2)
    for (id in returned) {
        if (id.isNotBlank()) folded.add(id.lowercase())
    }
    val out = ArrayList<String>()
    for (id in asked) {
        if (id.isBlank() || id in returned || id.lowercase() in folded) continue
        out.add(id)
    }
    return out
}

/**
 * Skip a channel only when every id we sent for it came back empty.
 * An id that was never sent, or a guide id that did return, keeps the channel eligible.
 */
internal fun guideMissCovers(streamId: String, epgId: String?, misses: Set<String>): Boolean {
    if (streamId.isBlank() || streamId !in misses) return false
    return epgId.isNullOrBlank() || epgId in misses
}

class EpgRepository(
    private val xtreamClient: XtreamClient = XtreamClient(XtreamClient.sharedHttp),
    xmltvByChannel: Map<String, List<EpgProgram>> = emptyMap()
) {
    private var guide = XmltvIndex.Guide.from(xmltvByChannel)
    private val programCache = LinkedHashMap<String, List<EpgProgram>>(CACHE_CAP, 0.75f, true)
    private val programCacheLock = Any()
    private val windows = LruCache<String, List<EpgProgram>>(512)
    private val nowAiring = ConcurrentHashMap<String, EpgNowNext>()
    private val parsedNames = ConcurrentHashMap<String, List<EpgProgram>>()
    private val inflight = ConcurrentHashMap<String, Mutex>()
    private val shortEpgGate = Semaphore(4)
    private val guideLock = Mutex()
    private val guideSaveLock = Mutex()
    private val guideStamps = ConcurrentHashMap<String, Long>()
    private val guideMissUntil = ConcurrentHashMap<String, Long>()
    private val guideMissesCleared = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var savedGuideAllowed = true
    @Volatile private var lightGuide = false
    private val lightMissesBypassed = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var missPlaylistId = ""
    private val guideChanges = MutableStateFlow(0)
    private val guideLinks = MutableStateFlow(0)
    private var disk: CatalogDb? = null
    private var refreshScope: kotlinx.coroutines.CoroutineScope? = null
    private var awaitGuideIds: (suspend () -> Unit)? = null
    private var playbackHold: () -> Boolean = { false }
    private var fullScreenHold: () -> Boolean = { false }
    private var tuneHold: () -> Boolean = { false }
    private var warmupJob: Job? = null
    private var warmupPlaylistId: String? = null
    private var cloudGuide: (suspend (String?, List<String>, Boolean) -> XmltvLoad)? = null
    @Volatile private var nameEpg = false
    @Volatile private var retryAt = 0L
    @Volatile private var downUntil = 0L
    @Volatile private var failures = 0
    @Volatile private var retryJob: Job? = null
    private val quiet = ConcurrentHashMap<String, Long>()
    private val liveEpgIds = ConcurrentHashMap<String, String>()
    private val guideIdMisses = ConcurrentHashMap<String, Int>()
    @Volatile private var guideLinkEpochValue = 0
    @Volatile private var loadedEpgPlaylist = ""
    @Volatile private var loadedEpgIdCount = -1
    private val storeDispatcher by lazy {
        java.util.concurrent.Executors.newSingleThreadExecutor { task ->
            Thread(task, "guide-store").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }.asCoroutineDispatcher()
    }

    val guideEpoch: StateFlow<Int> get() = guideChanges

    fun guideLinkEpoch(): Int = guideLinkEpochValue

    val guideLinksEpoch: StateFlow<Int> get() = guideLinks

    fun guideInMemory(): Boolean = guide.size > 0

    fun attach(
        db: CatalogDb,
        scope: kotlinx.coroutines.CoroutineScope,
        playbackHold: () -> Boolean = { false },
        fullScreenHold: () -> Boolean = { false },
        tuneHold: () -> Boolean = { false },
        awaitIds: (suspend () -> Unit)? = null
    ) {
        disk = db
        refreshScope = scope
        this.playbackHold = playbackHold
        this.fullScreenHold = fullScreenHold
        this.tuneHold = tuneHold
        awaitGuideIds = awaitIds
    }

    fun useCloudGuide(loader: suspend (String?, List<String>, Boolean) -> XmltvLoad) {
        cloudGuide = loader
    }

    fun useLightGuide(enabled: Boolean) {
        lightGuide = enabled
    }

    fun useXmltv(map: Map<String, List<EpgProgram>>) {
        if (map.isEmpty()) return
        guide = XmltvIndex.Guide.from(map)
    }

    private fun guideStamp(playlistId: String): Long {
        guideStamps[playlistId]?.let { return it }
        val saved = disk?.guideStamp(playlistId) ?: 0L
        guideStamps[playlistId] = saved
        return saved
    }

    fun useNameEpg(enabled: Boolean): Boolean {
        if (nameEpg == enabled) return false
        nameEpg = enabled
        if (enabled) {
            synchronized(programCacheLock) {
                programCache.entries.removeIf { it.value.isEmpty() }
            }
        } else {
            parsedNames.clear()
            synchronized(programCacheLock) { programCache.clear() }
            windows.evictAll()
        }
        return true
    }

    fun installNameEpg(playlistId: String, byChannel: Map<String, List<EpgProgram>>) {
        val prefix = "$playlistId::"
        parsedNames.keys.removeAll { it.startsWith(prefix) }
        var kept = 0
        for ((id, programs) in byChannel) {
            if (kept >= PARSED_NAMES_CAP) break
            parsedNames["$playlistId::$id"] = programs
            kept += 1
        }
        nameEpg = true
        synchronized(programCacheLock) {
            programCache.entries.removeIf { it.key.startsWith(prefix) && it.value.isEmpty() }
        }
        trimProgramCache()
        trimParsedNames()
    }

    suspend fun nowNext(
        playlist: SavedPlaylist?,
        channel: Channel
    ): EpgNowNext = withContext(Dispatchers.IO) {
            val cacheKeyNow = playlist?.id?.let { "$it:${channel.id}" }
            val now = System.currentTimeMillis()
            cacheKeyNow?.let { key ->
                nowAiring[key]?.takeIf { held ->
                    val end = held.now?.endMillis ?: 0L
                    end > now && held.hasReadyListing()
                }?.let { return@withContext it }
            }
            val programs = loadPrograms(playlist, channel).programs
            val painted = EpgUtils.nowNext(programs)
            if (cacheKeyNow != null && painted.hasReadyListing()) nowAiring[cacheKeyNow] = painted
            painted
    }

    suspend fun upcoming(playlist: SavedPlaylist?, channel: Channel): List<EpgProgram> =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val loaded = loadPrograms(playlist, channel).programs
            loaded.filter { it.endMillis > now }.sortedBy { it.startMillis }.take(96)
        }

    suspend fun pullUpcoming(
        playlist: SavedPlaylist,
        channels: List<Channel>
    ): Map<String, List<EpgProgram>> {
        if (channels.isEmpty()) return emptyMap()
        rememberEpgIds(playlist.id)
        warmupXtreamGuide(playlist)
        val pending = ArrayList<Pair<String, List<EpgProgram>>>()
        val gate = Mutex()
        val now = System.currentTimeMillis()
        val rows = coroutineScope {
            channels.map { channel ->
                async(Dispatchers.IO) {
                    val loaded = runCatching {
                        loadPrograms(playlist, channel, deferStore = true)
                    }.getOrNull()
                    val store = loaded?.pending
                    if (store != null) gate.withLock { pending.add(store) }
                    val upcoming = loaded?.programs.orEmpty()
                        .filter { it.endMillis > now }
                        .sortedBy { it.startMillis }
                        .take(96)
                    channel.id to upcoming
                }
            }.awaitAll()
        }
        if (pending.isNotEmpty()) {
            withContext(Dispatchers.IO) { disk?.writeEpgBatch(playlist.id, pending) }
        }
        val listed = channels.indices.count { index ->
            hasListing(channels[index], rows.getOrNull(index)?.second.orEmpty())
        }
        val withEpgId = channels.count { epgIdFor(it) != null }
        val sampleTitle = channels.indices.firstNotNullOfOrNull { index ->
            val channel = channels[index]
            rows.getOrNull(index)?.second?.firstOrNull { program ->
                hasListing(channel, listOf(program))
            }?.title?.take(40)
        }
        val miss = if (listed == 0 && channels.isNotEmpty()) {
            val sample = channels.first()
            " id=${sample.id} name=${sample.name.take(32)}"
        } else if (sampleTitle != null) {
            " sample=$sampleTitle"
        } else {
            ""
        }
        val stamp = guideStamps[playlist.id] ?: 0L
        val saved = if (stamp > 0L) "${(now - stamp) / 60_000L}m" else "none"
        com.olympus.iptv.AppLog.info(
            "Guide",
            "Guide listed $listed/${channels.size} saved=$saved epgIds=$withEpgId$miss"
        )
        for (index in channels.indices) {
            val channel = channels[index]
            val programs = rows.getOrNull(index)?.second.orEmpty()
            if (hasListing(channel, programs)) continue
            com.olympus.iptv.AppLog.info("Guide", explainGuide(playlist.id, channel, programs))
        }
        return rows.toMap()
    }

    private val guideScanStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    data class GuideScan(
        val rows: Int,
        val misses: Int,
        val noId: Int,
        val noRow: Int,
        val outside: Int,
        val hidden: Int
    ) {
        fun message(): String {
            if (rows == 0) {
                return "The guide scan finished, but no live channels were on the device yet."
            }
            return "Scanned $rows live channels. $misses have no listing.\n\n" +
                "No guide id: $noId\n" +
                "Nothing saved: $noRow\n" +
                "Saved listing is outside the current time: $outside\n" +
                "Title hidden: $hidden\n\n" +
                "Every empty channel is in the log, including Favorites, ESPN+, and NHL. You can download the log now."
        }
    }

    suspend fun scanGuideMisses(playlist: SavedPlaylist): GuideScan? = withContext(Dispatchers.IO) {
        if (!guideScanStarted.compareAndSet(false, true)) return@withContext null
        val db = disk ?: return@withContext GuideScan(0, 0, 0, 0, 0, 0)
        rememberEpgIds(playlist.id)
        val now = System.currentTimeMillis()
        var after = ""
        var rows = 0
        var misses = 0
        var noId = 0
        var noRow = 0
        var outside = 0
        var hidden = 0
        com.olympus.iptv.AppLog.info("Guide", "Guide scan started")
        while (true) {
            val page = db.liveGuideRows(playlist.id, after, GUIDE_PAGE)
            if (page.isEmpty()) break
            after = page.last().id
            val ids = ArrayList<String>(page.size * 2)
            for (row in page) {
                ids.add(row.id)
                val epg = row.epgId
                if (!epg.isNullOrBlank() && epg != row.id) ids.add(epg)
                val mapped = liveEpgIds[row.id]
                if (!mapped.isNullOrBlank() && mapped != row.id && mapped != epg) ids.add(mapped)
            }
            val cached = db.readEpgForChannels(
                playlist.id,
                ids,
                now - 3_600_000L,
                now + 14L * 3_600_000L
            )
            for (row in page) {
                rows += 1
                val mapped = liveEpgIds[row.id]?.takeIf {
                    it.isNotBlank() && !com.olympus.iptv.data.NameStrip.isDummyEpgId(it)
                }
                val onRow = row.epgId?.takeIf {
                    it.isNotBlank() && !com.olympus.iptv.data.NameStrip.isDummyEpgId(it)
                }
                val channel = Channel(
                    id = row.id,
                    name = row.name,
                    streamUrl = "",
                    groupTitle = row.groupTitle,
                    kind = ContentKind.LIVE,
                    epgChannelId = onRow ?: mapped
                )
                val saved = cached[row.id]
                    ?: onRow?.let { cached[it] }
                    ?: mapped?.let { cached[it] }
                val upcoming = saved?.filter { it.endMillis > now }
                val shown = when {
                    saved == null -> null
                    upcoming.isNullOrEmpty() -> emptyList()
                    else -> upcoming
                }
                if (shown != null && hasListing(channel, shown)) continue
                val line = explainGuideLine(channel, shown, onRow ?: mapped)
                misses += 1
                when {
                    line.contains("why=no-guide-id") -> noId += 1
                    line.contains("why=no-saved-row") -> noRow += 1
                    line.contains("why=saved-row-outside-window") -> outside += 1
                    line.contains("why=title-hidden") -> hidden += 1
                }
                com.olympus.iptv.AppLog.info("Guide", line)
            }
            yield()
        }
        val summary = GuideScan(rows, misses, noId, noRow, outside, hidden)
        com.olympus.iptv.AppLog.info(
            "Guide",
            "Guide scan done rows=$rows misses=$misses noGuideId=$noId noSavedRow=$noRow " +
                "outsideWindow=$outside titleHidden=$hidden"
        )
        summary
    }

    fun explainGuide(playlistId: String, channel: Channel, programs: List<EpgProgram>?): String {
        val mapped = liveEpgIds[channel.id]?.take(48)
        val onRow = channel.epgChannelId?.takeIf { it.isNotBlank() }?.take(48)
        val inDb = disk?.epgChannelId(playlistId, channel.id)?.take(48)
        val epg = mapped ?: onRow ?: inDb
        val title = programs?.firstOrNull { it.title.isNotBlank() }?.title?.take(40)
        val from = when {
            mapped != null -> "map"
            onRow != null -> "row"
            inDb != null -> "db"
            else -> "none"
        }
        val why = when {
            epg.isNullOrBlank() -> "no-guide-id"
            programs == null -> "no-saved-row"
            programs.isEmpty() -> "saved-row-outside-window"
            !hasListing(channel, programs) -> "title-hidden"
            else -> "ok"
        }
        return explainGuideLine(channel, programs, epg, from, why, title)
    }

    private fun explainGuideLine(
        channel: Channel,
        programs: List<EpgProgram>?,
        epg: String?,
        from: String? = null,
        why: String? = null,
        title: String? = null
    ): String {
        val mapped = liveEpgIds[channel.id]?.take(48)
        val onRow = channel.epgChannelId?.takeIf { it.isNotBlank() }?.take(48)
        val resolved = epg ?: mapped ?: onRow
        val source = from ?: when {
            mapped != null -> "map"
            onRow != null -> "row"
            resolved != null -> "db"
            else -> "none"
        }
        val shownTitle = title ?: programs?.firstOrNull { it.title.isNotBlank() }?.title?.take(40)
        val reason = why ?: when {
            resolved.isNullOrBlank() -> "no-guide-id"
            programs == null -> "no-saved-row"
            programs.isEmpty() -> "saved-row-outside-window"
            !hasListing(channel, programs) -> "title-hidden"
            else -> "ok"
        }
        val group = channel.groupTitle?.take(32)?.ifBlank { null } ?: "-"
        return "Guide miss why=$reason group=$group id=${channel.id} name=${channel.name.take(24)} " +
            "epg=${resolved ?: "-"} from=$source saved=${programs?.size ?: -1} title=${shownTitle ?: "-"}"
    }

    suspend fun forceGuide(playlist: SavedPlaylist) {
        if (!savedGuideAllowed) return
        if (playlist.type != PlaylistType.XTREAM) return
        guideStamps[playlist.id] = 0L
        disk?.saveGuideStamp(playlist.id, 0L)
        ensureXtreamGuide(playlist)
    }

    fun allowSavedGuide(allowed: Boolean) {
        savedGuideAllowed = allowed
        if (!allowed) {
            synchronized(programCacheLock) { programCache.clear() }
            windows.evictAll()
            guide = XmltvIndex.Guide.from(emptyMap())
            guideChanged()
        }
    }

    fun warmupXtreamGuide(playlist: SavedPlaylist) {
        if (!savedGuideAllowed) return
        if (playlist.type != PlaylistType.XTREAM) return
        if (warmupJob?.isActive == true && warmupPlaylistId == playlist.id) return
        warmupPlaylistId = playlist.id
        warmupJob = refreshScope?.launch(Dispatchers.IO) {
            loadStoredGuideMisses(playlist.id)
            if (disk?.guideSaved(playlist.id) != true) {
                guideMissUntil.clear()
                disk?.clearAllGuideMisses(playlist.id)
            }
            ensureXtreamGuide(playlist)
        }
    }

    private suspend fun waitForPictureWindow() {
        while (fullScreenHold() || playbackHold() || tuneHold()) delay(400)
    }

    private fun liveKeepChannels(db: CatalogDb, playlistId: String): Set<String> {
        val keep = HashSet<String>()
        var after = ""
        while (true) {
            val rows = db.liveGuideRows(playlistId, after, GUIDE_PAGE)
            if (rows.isEmpty()) break
            after = rows.last().id
            for (row in rows) {
                if (row.id.isNotBlank()) {
                    keep.add(row.id)
                    keep.add(XmltvIndex.foldKey(row.id))
                }
                row.epgId?.takeIf { it.isNotBlank() }?.let { epgId ->
                    keep.add(epgId)
                    keep.add(XmltvIndex.foldKey(epgId))
                }
                row.streamKey?.takeIf { it.isNotBlank() }?.let { keep.add(it) }
            }
        }
        return keep
    }

    private val fillOwner = Any()
    private var fillTask: kotlinx.coroutines.Deferred<Map<String, List<EpgProgram>>>? = null
    private var fillIds: Set<String> = emptySet()
    private val userGuide = java.util.concurrent.atomic.AtomicInteger()
    private var shelfJob: Job? = null
    private var shelfPlaylist: String? = null
    private val shelfDispatcher = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            task.run()
        }, "epg-shelf").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }.asCoroutineDispatcher()

    fun beginUserGuide() {
        userGuide.incrementAndGet()
    }

    fun endUserGuide() {
        userGuide.updateAndGet { if (it > 0) it - 1 else 0 }
    }

    /** Saves listings for live channels the user has not opened yet. */
    fun warmShelf(playlist: SavedPlaylist) {
        if (playlist.type != PlaylistType.XTREAM) return
        val scope = refreshScope ?: return
        synchronized(fillOwner) {
            if (shelfJob?.isActive == true && shelfPlaylist == playlist.id) return
            shelfPlaylist = playlist.id
            shelfJob = scope.launch(shelfDispatcher) {
                try {
                    runShelf(playlist)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    com.olympus.iptv.AppLog.info(
                        "Guide",
                        "Guide shelf stopped: ${error.message ?: error.javaClass.simpleName}"
                    )
                }
            }
        }
    }

    /**
     * Listings for these channels. Rows already on the device come back without a download.
     * A request already running for these channels is shared instead of started again.
     */
    suspend fun fillVisible(playlist: SavedPlaylist, channels: List<Channel>): Map<String, List<EpgProgram>> {
        if (playlist.type != PlaylistType.XTREAM || channels.isEmpty()) return emptyMap()
        val want = LinkedHashSet<String>()
        for (channel in channels) {
            if (channel.kind != ContentKind.LIVE || channel.id.isBlank()) continue
            want.add(channel.id)
            if (want.size == 80) break
        }
        if (want.isEmpty()) return emptyMap()
        val scope = refreshScope
        val task = synchronized(fillOwner) {
            val current = fillTask
            if (current != null && current.isActive && fillIds.containsAll(want)) {
                current
            } else if (scope == null) {
                null
            } else {
                val asked = channels.filter { it.id in want }
                val created = scope.async(Dispatchers.IO) { fillVisibleLocked(playlist, asked) }
                fillTask = created
                fillIds = want
                created
            }
        }
        if (task == null) {
            return withContext(Dispatchers.IO) {
                fillVisibleLocked(playlist, channels.filter { it.id in want })
            }
        }
        return try {
            task.await().filterKeys { it in want }
        } finally {
            synchronized(fillOwner) {
                if (fillTask === task && task.isCompleted) fillTask = null
            }
        }
    }

    fun loadStoredGuideMisses(playlistId: String) {
        if (playlistId.isBlank()) return
        val db = disk ?: return
        if (missPlaylistId != playlistId) {
            guideMissUntil.clear()
            missPlaylistId = playlistId
        }
        val now = System.currentTimeMillis()
        for ((id, until) in db.guideMisses(playlistId, now)) {
            val held = guideMissUntil[id]
            if (held == null || held < until) guideMissUntil[id] = until
        }
    }

    private suspend fun fillVisibleLocked(
        playlist: SavedPlaylist,
        channels: List<Channel>
    ): Map<String, List<EpgProgram>> {
        if (!savedGuideAllowed) return emptyMap()
        loadStoredGuideMisses(playlist.id)
        val startedNs = System.nanoTime()
        val now = System.currentTimeMillis()
        val horizon = now + GUIDE_AHEAD_MS
        val out = LinkedHashMap<String, List<EpgProgram>>()
        val need = ArrayList<Channel>()
        val db = disk
        val misses = openGuideMisses(now)
        for (channel in channels) {
            if (channel.kind != ContentKind.LIVE) continue
            val remembered = rememberedUpcoming(playlist, channel)
            if (!remembered.isNullOrEmpty()) {
                out[channel.id] = remembered
            }
        }
        if (db != null) {
            val storedIds = LinkedHashSet<String>()
            for (channel in channels) {
                if (channel.kind != ContentKind.LIVE || out.containsKey(channel.id)) continue
                for (key in guideKeys(channel)) {
                    if (key.isNotBlank()) storedIds.add(key)
                }
            }
            val cached = if (storedIds.isEmpty()) {
                emptyMap()
            } else {
                db.readEpgForChannels(
                    playlist.id,
                    storedIds,
                    EpgPaint.fromMs(now),
                    EpgPaint.toMs(now),
                    titlesOnly = true
                )
            }
            for (channel in channels) {
                if (channel.kind != ContentKind.LIVE || out.containsKey(channel.id)) continue
                val list = guideKeys(channel).firstNotNullOfOrNull { key ->
                    cached[key]?.takeIf { it.isNotEmpty() }
                }
                val upcoming = list?.filter { it.endMillis > now }?.sortedBy { it.startMillis }?.take(96).orEmpty()
                if (upcoming.isEmpty()) {
                    val savedGuide = disk?.guideSaved(playlist.id) == true
                    if (!savedGuide || !guideMissCovers(channel.id, epgIdFor(channel), misses)) need.add(channel)
                } else {
                    out[channel.id] = upcoming
                    putCache(cacheKey(playlist, channel), upcoming)
                    if (!EpgDiff.coversNow(upcoming, now)) need.add(channel)
                }
            }
        } else {
            for (channel in channels) {
                if (channel.kind != ContentKind.LIVE || out.containsKey(channel.id)) continue
                val savedGuide = disk?.guideSaved(playlist.id) == true
                if (!savedGuide || !guideMissCovers(channel.id, epgIdFor(channel), misses)) need.add(channel)
            }
        }
        if (need.isEmpty()) {
            noteVisibleGuide(startedNs, channels.size, out.size, "cache")
            return out
        }
        if (db != null) {
            rememberEpgIds(playlist.id)
            linkGuideIdsByStreamKey(db, playlist.id)
            val remain = ArrayList<Channel>()
            val storedIds = LinkedHashSet<String>()
            for (channel in need) {
                for (key in guideKeys(channel)) {
                    if (key.isNotBlank()) storedIds.add(key)
                }
            }
            val cached = if (storedIds.isEmpty()) {
                emptyMap()
            } else {
                db.readEpgForChannels(
                    playlist.id,
                    storedIds,
                    EpgPaint.fromMs(now),
                    EpgPaint.toMs(now),
                    titlesOnly = true
                )
            }
            for (channel in need) {
                val list = guideKeys(channel).firstNotNullOfOrNull { key ->
                    cached[key]?.takeIf { it.isNotEmpty() }
                }
                val upcoming = list?.filter { it.endMillis > now }?.sortedBy { it.startMillis }?.take(96).orEmpty()
                if (upcoming.isEmpty()) {
                    remain.add(channel)
                } else {
                    out[channel.id] = upcoming
                    putCache(cacheKey(playlist, channel), upcoming)
                    if (!EpgDiff.coversNow(upcoming, now)) remain.add(channel)
                }
            }
            need.clear()
            need.addAll(remain)
            if (need.isEmpty()) {
                noteVisibleGuide(startedNs, channels.size, out.size, "linked")
                return out
            }
        }
        refreshVisibleGuideIds(playlist.id, need)
        rememberEpgIds(playlist.id)
        val ids = cloudGuideAskIds(need)
        if (ids.isEmpty()) return out
        val fetched = try {
            cloudGuide?.invoke(null, ids.toList(), false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            com.olympus.iptv.AppLog.info("Guide", "Visible guide did not load: ${error.message ?: error.javaClass.simpleName}")
            null
        }
        if (fetched == null || fetched.failed || fetched.programs.isEmpty()) {
            fillNeedFromProvider(playlist, need, now, horizon, out)
            noteVisibleGuide(startedNs, channels.size, out.size, "provider fallback")
            return out
        }
        val folded = HashMap<String, List<EpgProgram>>(fetched.programs.size)
        for ((id, list) in fetched.programs) folded.putIfAbsent(id.lowercase(), list)
        val pending = ArrayList<Pair<String, List<EpgProgram>>>()
        for (channel in need) {
            var programs = emptyList<EpgProgram>()
            for (id in guideKeys(channel)) {
                val hit = fetched.programs[id] ?: folded[id.lowercase()]
                if (!hit.isNullOrEmpty()) {
                    programs = hit
                    break
                }
            }
            if (programs.isEmpty()) continue
            val real = ArrayList<EpgProgram>(programs.size.coerceAtMost(96))
            for (program in programs) {
                if (program.startMillis >= horizon || program.endMillis <= now - 3_600_000L) continue
                if (program.title.isBlank()) continue
                real.add(program)
                if (real.size == 96) break
            }
            if (real.isEmpty()) continue
            out[channel.id] = real
            putCache(cacheKey(playlist, channel), real)
            pending.add(channel.id to real)
            val epg = epgIdFor(channel)
            if (!epg.isNullOrBlank() && epg != channel.id) pending.add(epg to real)
        }
        if (pending.isNotEmpty()) disk?.writeGuideRows(playlist.id, pending)
        val store = disk
        if (pending.isEmpty() && fetched.programs.isNotEmpty() && store != null) {
            val stored = ArrayList<Pair<String, List<EpgProgram>>>(fetched.programs.size)
            for ((id, programs) in fetched.programs) {
                if (id.isBlank() || programs.isEmpty()) continue
                stored.add(id to programs)
            }
            if (stored.isNotEmpty()) {
                for (chunk in stored.chunked(200)) store.writeGuideRows(playlist.id, chunk)
                linkGuideIdsByStreamKey(store, playlist.id)
                val storedIds = LinkedHashSet<String>()
                for (channel in need) storedIds.addAll(guideKeys(channel))
                val cached = store.readEpgForChannels(
                    playlist.id,
                    storedIds,
                    EpgPaint.fromMs(now),
                    EpgPaint.toMs(now),
                    titlesOnly = true
                )
                for (channel in need) {
                    if (channel.id in out) continue
                    val list = guideKeys(channel).firstNotNullOfOrNull { key ->
                        cached[key]?.takeIf { it.isNotEmpty() }
                    } ?: continue
                    val upcoming = list.filter { it.endMillis > now }.sortedBy { it.startMillis }.take(96)
                    if (upcoming.isEmpty()) continue
                    out[channel.id] = upcoming
                    putCache(cacheKey(playlist, channel), upcoming)
                    pending.add(channel.id to upcoming)
                }
            }
        }
        val returned = HashSet<String>(pending.size)
        for ((id, _) in pending) returned.add(id)
        forgetGuideMisses(returned)
        val still = need.filter { it.id !in out }
        if (still.isNotEmpty()) {
            fillNeedFromProvider(playlist, still, now, horizon, out)
        } else {
            rememberGuideMisses(unansweredGuideIds(ids, returned), System.currentTimeMillis())
        }
        noteVisibleGuide(startedNs, channels.size, out.size, "cloud delivered=${fetched.delivered} kept=${fetched.programs.size}")
        return out
    }

    private suspend fun fillNeedFromProvider(
        playlist: SavedPlaylist,
        channels: List<Channel>,
        now: Long,
        horizon: Long,
        out: LinkedHashMap<String, List<EpgProgram>>
    ) {
        if (channels.isEmpty()) return
        val asked = if (channels.size > PROVIDER_FALLBACK) channels.take(PROVIDER_FALLBACK) else channels
        val listed = coroutineScope {
            asked.map { channel ->
                async(Dispatchers.IO) {
                    channel to runCatching { quickProviderListing(playlist, channel) }.getOrDefault(emptyList())
                }
            }.awaitAll()
        }
        val pending = ArrayList<Pair<String, List<EpgProgram>>>()
        val found = HashSet<String>()
        val missed = ArrayList<String>()
        for ((channel, programs) in listed) {
            val real = ArrayList<EpgProgram>(programs.size.coerceAtMost(96))
            for (program in programs) {
                if (program.startMillis >= horizon || program.endMillis <= now - 3_600_000L) continue
                if (program.title.isBlank()) continue
                real.add(program)
                if (real.size == 96) break
            }
            if (real.isEmpty()) {
                missed.add(channel.id)
                channel.epgChannelId?.takeIf { it.isNotBlank() }?.let { missed.add(it) }
                continue
            }
            out[channel.id] = real
            putCache(cacheKey(playlist, channel), real)
            pending.add(channel.id to real)
            found.add(channel.id)
            val epg = epgIdFor(channel)
            if (!epg.isNullOrBlank() && epg != channel.id) {
                pending.add(epg to real)
                found.add(epg)
            }
        }
        if (pending.isNotEmpty()) disk?.writeGuideRows(playlist.id, pending)
        forgetGuideMisses(found)
        rememberGuideMisses(missed, System.currentTimeMillis())
    }

    private fun noteVisibleGuide(startedNs: Long, channels: Int, ready: Int, note: String) {
        if (!com.olympus.iptv.BuildConfig.DEBUG) return
        val ms = (System.nanoTime() - startedNs) / 1_000_000L
        com.olympus.iptv.AppLog.info("Guide", "Visible guide ${ms}ms channels=$channels ready=$ready $note")
    }

    private suspend fun runShelf(playlist: SavedPlaylist) {
        val db = disk ?: return
        waitForPictureWindow()
        val startedNs = System.nanoTime()
        val now = System.currentTimeMillis()
        val bypassMisses = lightGuide && lightMissesBypassed.compareAndSet(false, true)
        if (guideMissesCleared.compareAndSet(false, true) || bypassMisses) {
            guideMissUntil.clear()
            db.clearAllGuideMisses(playlist.id)
        }
        if (!bypassMisses) loadStoredGuideMisses(playlist.id)
        val fresh = db.warmFreshEpgIds(playlist.id, now - CatalogDb.EPG_KEEP_MS)
        val remembered = openGuideMisses(now).size
        var after = ""
        var asked = 0
        var stored = 0
        while (true) {
            yieldToGuide()
            val page = db.warmLiveGuidePage(playlist.id, after, 80)
            if (page.isEmpty()) break
            after = page.last().id
            val missing = ArrayList<Channel>()
            for (row in page) {
                val epg = row.epgId
                if (row.id in fresh || (!epg.isNullOrBlank() && epg in fresh)) continue
                if (guideMissCovers(row.id, epg, openGuideMisses(now))) continue
                missing.add(
                    Channel(
                        id = row.id,
                        name = row.name,
                        streamUrl = "",
                        groupTitle = row.groupTitle,
                        kind = ContentKind.LIVE,
                        epgChannelId = row.epgId
                    )
                )
            }
            var repeated = false
            for (batch in missing.chunked(80)) {
                yieldToGuide()
                val pull = pullShelf(playlist, batch, retainAll = true)
                if (pull.failed) {
                    repeated = true
                    break
                }
                var added = 0
                for (id in pull.savedIds) {
                    if (fresh.add(id)) added++
                }
                stored += added
                asked += batch.size
                if (shelfRepeatedFile(pull.delivered, batch.size, added)) {
                    repeated = true
                    break
                }
            }
            if (repeated) break
            if (LineupClient.cloudAuthPaused()) break
        }
        val shelfMs = (System.nanoTime() - startedNs) / 1_000_000L
        com.olympus.iptv.AppLog.info(
            "Guide",
            "Guide shelf checked the lineup in ${shelfMs}ms, fetched $asked, stored $stored, remembered $remembered"
        )
    }

    private suspend fun yieldToGuide() {
        var spins = 0
        while (spins < 400 && (userGuide.get() > 0 || fillTask?.isActive == true || playbackHold())) {
            delay(100)
            spins += 1
        }
        while (playbackHold()) {
            delay(400)
        }
    }

    private data class ShelfPull(val savedIds: Set<String>, val delivered: Int, val failed: Boolean = false)

    private suspend fun pullShelf(
        playlist: SavedPlaylist,
        channels: List<Channel>,
        retainAll: Boolean
    ): ShelfPull {
        if (channels.isEmpty()) return ShelfPull(emptySet(), 0)
        val now = System.currentTimeMillis()
        val horizon = now + GUIDE_AHEAD_MS
        rememberEpgIds(playlist.id)
        val ids = cloudGuideAskIds(channels)
        if (ids.isEmpty()) return ShelfPull(emptySet(), 0)
        val fetched = try {
            cloudGuide?.invoke(null, ids.toList(), retainAll) ?: return ShelfPull(emptySet(), 0)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            com.olympus.iptv.AppLog.info(
                "Guide",
                "Guide shelf did not load: ${error.message ?: error.javaClass.simpleName}"
            )
            return ShelfPull(emptySet(), 0)
        }
        if (fetched.failed) {
            return ShelfPull(emptySet(), 0, failed = true)
        }
        if (fetched.programs.isEmpty() && fetched.delivered <= 0) {
            return ShelfPull(emptySet(), 0)
        }
        val pending = ArrayList<Pair<String, List<EpgProgram>>>()
        val saved = HashSet<String>()
        for ((channelId, programs) in fetched.programs) {
            val real = ArrayList<EpgProgram>(programs.size.coerceAtMost(96))
            for (program in programs) {
                if (program.startMillis >= horizon || program.endMillis <= now - 3_600_000L) continue
                if (program.title.isBlank()) continue
                real.add(program)
                if (real.size == 96) break
            }
            if (real.isEmpty() || channelId.isBlank()) continue
            pending.add(channelId to real)
            saved.add(channelId)
        }
        val db = disk
        if (db != null && pending.isNotEmpty()) {
            for (chunk in pending.chunked(200)) db.writeGuideRows(playlist.id, chunk)
        }
        val delivered = if (fetched.delivered > 0) fetched.delivered else fetched.programs.size
        forgetGuideMisses(saved)
        rememberGuideMisses(unansweredGuideIds(ids, saved), now)
        return ShelfPull(saved, delivered)
    }

    private fun openGuideMisses(now: Long): Set<String> {
        if (guideMissUntil.isEmpty()) return emptySet()
        val open = HashSet<String>()
        val expired = ArrayList<String>()
        for ((id, until) in guideMissUntil) {
            if (until <= now) expired.add(id) else open.add(id)
        }
        for (id in expired) guideMissUntil.remove(id)
        return open
    }

    private fun rememberGuideMisses(ids: Collection<String>, now: Long) {
        if (ids.isEmpty()) return
        val until = now + GUIDE_REFRESH_MS
        val kept = ArrayList<String>(ids.size)
        for (id in ids) {
            if (id.isBlank()) continue
            guideMissUntil[id] = until
            kept.add(id)
        }
        val playlistId = missPlaylistId
        if (playlistId.isNotBlank() && kept.isNotEmpty()) {
            disk?.saveGuideMisses(playlistId, kept, until)
        }
    }

    private fun forgetGuideMisses(ids: Collection<String>) {
        if (ids.isEmpty()) return
        for (id in ids) guideMissUntil.remove(id)
        val playlistId = missPlaylistId
        if (playlistId.isNotBlank()) disk?.clearGuideMisses(playlistId, ids)
    }

    private fun rememberWindows(channelId: String, programs: List<EpgProgram>, now: Long) {
        val start = now / EpgWindow.BUCKET_MS * EpgWindow.BUCKET_MS
        for (step in 0L..2L) {
            val at = start + step * EpgWindow.BUCKET_MS
            windows.put(EpgWindow.key(channelId, at), EpgWindow.slice(programs, at))
        }
    }

    suspend fun sameShow(playlist: SavedPlaylist?, channel: Channel, title: String): List<EpgProgram> =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            loadPrograms(playlist, channel).programs
                .filter { it.endMillis > now && com.olympus.iptv.data.ShowNames.same(it.title, title) }
                .sortedBy { it.startMillis }
                .take(24)
        }

    private suspend fun ensureXtreamGuide(playlist: SavedPlaylist) {
        if (!savedGuideAllowed) return
        if (playlist.type != PlaylistType.XTREAM) return
        guideSaveLock.withLock {
            ensureXtreamGuideLocked(playlist)
        }
    }

    private suspend fun ensureXtreamGuideLocked(playlist: SavedPlaylist) {
        val published = guideLock.withLock {
            val started = System.currentTimeMillis()
            if (started < retryAt) return@withLock null
            val db = disk
            if (db?.guideSaved(playlist.id) == true &&
                started - guideStamp(playlist.id) < GUIDE_REFRESH_MS
            ) {
                return@withLock null
            }
            waitForPictureWindow()
            val cloudIds = db?.let { cloudGuideIdsForPlaylist(it, playlist.id) }.orEmpty()
            var fetched = try {
                if (cloudIds.isEmpty()) {
                    XmltvLoad()
                } else {
                    waitForPictureWindow()
                    cloudGuide?.invoke(db?.guideEtag(playlist.id), cloudIds, false) ?: XmltvLoad()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                com.olympus.iptv.AppLog.info("Guide", "Cloud guide did not load: ${error.message ?: error.javaClass.simpleName}")
                XmltvLoad(failed = true)
            }
            if (fetched.failed || (fetched.programs.isEmpty() && !fetched.unchanged)) {
                waitForPictureWindow()
                val grid = if (DispatcharrLive.apiReady(playlist)) {
                    runCatching { DispatcharrLive.fetchEpgGrid(playlist) }.getOrDefault(emptyMap())
                } else {
                    emptyMap()
                }
                if (grid.isNotEmpty()) {
                    fetched = XmltvLoad(programs = grid, etag = "dispatcharr-grid")
                    com.olympus.iptv.AppLog.info("Guide", "Cloud guide missed; loaded the Dispatcharr grid")
                } else {
                    val keep = db?.let { liveKeepChannels(it, playlist.id) }?.takeIf { it.isNotEmpty() }
                    val provider = try {
                        xtreamClient.fetchXmltv(
                            playlist,
                            keepChannels = keep,
                            previousEtag = db?.guideEtag(playlist.id)
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        guideFailed(playlist, unreachable = isUnreachable(error), empty = false)
                        return@withLock null
                    }
                    if (provider.unchanged || provider.programs.isNotEmpty()) {
                        fetched = provider
                        com.olympus.iptv.AppLog.info("Guide", "Cloud guide missed; loaded the provider XMLTV")
                    } else {
                        guideFailed(playlist, unreachable = false, empty = true)
                        return@withLock null
                    }
                }
            }
            if (fetched.unchanged) {
                if (db?.guideSaved(playlist.id) == true) {
                    val now = System.currentTimeMillis()
                    guideStamps[playlist.id] = now
                    db.saveGuideStamp(playlist.id, now)
                    com.olympus.iptv.AppLog.info("Guide", "Guide file unchanged; kept the saved listings")
                } else {
                    com.olympus.iptv.AppLog.info("Guide", "Guide file unchanged, but the device save was not finished")
                }
                return@withLock null
            }
            if (fetched.programs.isEmpty()) {
                retryAt = System.currentTimeMillis() + 15L * 60_000L
                com.olympus.iptv.AppLog.info("Guide", "Guide has no listings yet; kept the saved guide")
                scheduleRetry(playlist)
                return@withLock null
            }
            if (db != null) {
                kotlinx.coroutines.withTimeoutOrNull(45_000L) { awaitGuideIds?.invoke() }
                rememberEpgIds(playlist.id)
                linkGuideIdsByStreamKey(db, playlist.id)
                absorbStoredGuideIds(db, playlist.id)
                linkGuideIdsByStreamKey(db, playlist.id)
            }
            failures = 0
            retryAt = 0L
            downUntil = 0L
            val index = XmltvIndex.Guide.from(fetched.programs, indexNames = false)
            val now = System.currentTimeMillis()
            guide = index
            guideChanged()
            Triple(now, index, fetched.etag)
        } ?: return
        val (now, index, etag) = published
        val db = disk ?: return
        waitForPictureWindow()
        val result = runCatching {
            withContext(storeDispatcher) { storeGuide(db, playlist.id, index) }
        }.onFailure { error ->
            if (error is CancellationException) throw error
            com.olympus.iptv.AppLog.error("Guide", "Saving the guide on the device failed", error)
        }.getOrNull()
        if (result == null || result.stored == 0) {
            guideStamps.remove(playlist.id)
            com.olympus.iptv.AppLog.info("Guide", "Guide kept in memory; nothing was saved on the device")
            return
        }
        db.saveGuideStamp(playlist.id, now)
        db.markGuideSaved(playlist.id, etag?.takeIf { it.isNotBlank() } ?: "provider-xmltv")
        guideStamps[playlist.id] = now
        streamLinksPlaylist = null
        guide = XmltvIndex.Guide.EMPTY
        val secs = (System.currentTimeMillis() - now) / 1000L
        com.olympus.iptv.AppLog.info(
            "Guide",
            "Guide saved for ${result.stored}/${result.total} live channels " +
                "(1:1 ids=${result.exact}, by name=${result.named}) in ${secs}s"
        )
        guideChanged()
    }

    fun noteGuideIds(playlistId: String) {
        refreshGuideLinks(playlistId, force = true)
    }

    private fun rememberEpgIds(playlistId: String) {
        refreshGuideLinks(playlistId, force = false)
    }

    private fun refreshGuideLinks(playlistId: String, force: Boolean) {
        if (force) streamLinksPlaylist = null
        val db = disk ?: return
        val count = db.liveEpgIdCount(playlistId)
        if (!force &&
            playlistId == loadedEpgPlaylist &&
            count == loadedEpgIdCount &&
            liveEpgIds.isNotEmpty()
        ) {
            return
        }
        if (count <= 0 && liveEpgIds.isEmpty()) return
        val ids = db.liveEpgIds(playlistId)
        if (ids.isEmpty()) return
        var changed = liveEpgIds.isEmpty() || playlistId != loadedEpgPlaylist
        if (!changed) {
            for ((id, epg) in ids) {
                if (liveEpgIds[id] != epg) {
                    changed = true
                    break
                }
            }
        }
        liveEpgIds.putAll(ids)
        loadedEpgPlaylist = playlistId
        loadedEpgIdCount = count
        if (!changed) return
        guideIdMisses.clear()
        guideLinkEpochValue += 1
        guideLinks.value = guideLinkEpochValue
    }

    @Volatile private var streamLinksPlaylist: String? = null
    @Volatile private var streamLinkRunning = false

    internal fun refreshVisibleGuideIds(playlistId: String, channels: List<Channel>) {
        val db = disk
        if (db != null && streamLinksPlaylist != playlistId && !streamLinkRunning) {
            streamLinkRunning = true
            val scope = refreshScope
            if (scope == null) {
                streamLinkRunning = false
            } else {
                scope.launch(Dispatchers.IO) {
                    try {
                        rememberEpgIds(playlistId)
                        linkGuideIdsByStreamKey(db, playlistId)
                        streamLinksPlaylist = playlistId
                    } finally {
                        streamLinkRunning = false
                    }
                }
            }
        }
        val epoch = guideLinkEpochValue
        val need = ArrayList<String>()
        for (channel in channels) {
            if (channel.kind != ContentKind.LIVE || channel.id.isBlank()) continue
            if (!liveEpgIds[channel.id].isNullOrBlank()) continue
            if (guideIdMisses[channel.id] == epoch) continue
            need.add(channel.id)
        }
        if (need.isEmpty()) return
        val fresh = disk?.epgIdsFor(playlistId, need).orEmpty()
        var updated = false
        for (id in need) {
            val epg = fresh[id]?.takeIf {
                it.isNotBlank() && !com.olympus.iptv.data.NameStrip.isDummyEpgId(it)
            }
            if (epg == null) {
                guideIdMisses[id] = epoch
                continue
            }
            guideIdMisses.remove(id)
            if (liveEpgIds.put(id, epg) != epg) updated = true
        }
        if (updated) {
            guideLinkEpochValue += 1
            guideLinks.value = guideLinkEpochValue
        }
    }

    fun guideKeys(channel: Channel): List<String> {
        val out = LinkedHashSet<String>()
        if (channel.id.isNotBlank()) out.add(channel.id)
        val epg = epgIdFor(channel)
        if (!epg.isNullOrBlank()) out.add(epg)
        val own = channel.epgChannelId
        if (!own.isNullOrBlank()) out.add(own)
        return out.toList()
    }

    private fun cloudGuideIdsForPlaylist(db: CatalogDb, playlistId: String): List<String> {
        val ids = LinkedHashSet<String>()
        var after = ""
        while (true) {
            val rows = db.liveGuideRows(playlistId, after, GUIDE_PAGE)
            if (rows.isEmpty()) break
            after = rows.last().id
            for (row in rows) {
                row.epgId?.takeIf { it.isNotBlank() }?.let { ids.add(it) }
                if (row.id.isNotBlank()) ids.add(row.id)
            }
        }
        return ids.toList()
    }

    private fun cloudGuideAskIds(channels: List<Channel>): List<String> {
        val epg = LinkedHashSet<String>()
        val stream = LinkedHashSet<String>()
        for (channel in channels) {
            val mapped = epgIdFor(channel)
            if (!mapped.isNullOrBlank()) epg.add(mapped)
            val own = channel.epgChannelId?.takeIf { it.isNotBlank() }
            if (!own.isNullOrBlank()) epg.add(own)
            if (channel.id.isNotBlank()) stream.add(channel.id)
        }
        val out = ArrayList<String>(80)
        for (id in epg) {
            out.add(id)
            if (out.size == 80) return out
        }
        for (id in stream) {
            if (id in epg) continue
            out.add(id)
            if (out.size == 80) return out
        }
        return out
    }

    private fun linkGuideIdsByStreamKey(db: CatalogDb, playlistId: String) {
        val byKey = HashMap<String, String>(liveEpgIds.size)
        for ((id, epg) in liveEpgIds) {
            if (epg.isNotBlank() && !com.olympus.iptv.data.NameStrip.isDummyEpgId(epg)) byKey[id] = epg
        }
        val byName = HashMap<String, MutableList<CatalogDb.LiveGuideRow>>()
        val need = ArrayList<Pair<String, String>>()
        var after = ""
        while (true) {
            val rows = db.liveGuideRows(playlistId, after, GUIDE_PAGE)
            if (rows.isEmpty()) break
            after = rows.last().id
            for (row in rows) {
                val known = row.epgId?.takeIf {
                    it.isNotBlank() && !com.olympus.iptv.data.NameStrip.isDummyEpgId(it)
                } ?: liveEpgIds[row.id]?.takeIf {
                    it.isNotBlank() && !com.olympus.iptv.data.NameStrip.isDummyEpgId(it)
                }
                val nameKey = com.olympus.iptv.data.NameStrip.guideAliasKey(row.name)
                if (nameKey.length >= 4) {
                    byName.getOrPut(nameKey) { ArrayList(2) }.add(row)
                }
                val key = row.streamKey
                if (known != null) {
                    if (key != null) byKey.putIfAbsent(key, known)
                    if (liveEpgIds[row.id].isNullOrBlank()) liveEpgIds[row.id] = known
                } else if (key != null && key != row.id) {
                    need.add(row.id to key)
                }
            }
        }
        val patch = HashMap<String, String>()
        val checkedKeys = HashSet<String>()
        for ((id, key) in need) {
            var epg = byKey[key]
            if (epg == null && checkedKeys.add(key)) {
                val stored = db.readEpg(playlistId, key)?.second
                if (!stored.isNullOrEmpty()) {
                    byKey[key] = key
                    epg = key
                }
            }
            if (epg == null) continue
            if (liveEpgIds[id] == epg) continue
            liveEpgIds[id] = epg
            patch[id] = epg
            val saved = db.readEpg(playlistId, key)?.second
            if (!saved.isNullOrEmpty()) db.writeEpg(playlistId, id, saved)
        }
        for ((_, named) in byName) {
            if (named.size < 2) continue
            var donorId: String? = null
            var donorEpg: String? = null
            var donorSaved: List<com.olympus.iptv.data.EpgProgram>? = null
            var conflict = false
            for (row in named) {
                val saved = savedGuideListing(db, playlistId, row) ?: continue
                val epg = row.epgId?.takeIf {
                    it.isNotBlank() && !com.olympus.iptv.data.NameStrip.isDummyEpgId(it)
                } ?: liveEpgIds[row.id]?.takeIf {
                    it.isNotBlank() && !com.olympus.iptv.data.NameStrip.isDummyEpgId(it)
                } ?: row.id
                if (donorSaved == null) {
                    donorSaved = saved
                    donorEpg = epg
                    donorId = row.id
                } else if (!sameGuideListing(donorSaved, saved)) {
                    conflict = true
                    break
                }
            }
            if (donorSaved == null) {
                for (row in named) {
                    val epg = row.epgId?.takeIf {
                        it.isNotBlank() && !com.olympus.iptv.data.NameStrip.isDummyEpgId(it)
                    } ?: liveEpgIds[row.id]?.takeIf {
                        it.isNotBlank() && !com.olympus.iptv.data.NameStrip.isDummyEpgId(it)
                    } ?: continue
                    if (donorEpg == null) {
                        donorEpg = epg
                        donorId = row.id
                    } else if (donorEpg != epg) {
                        conflict = true
                        break
                    }
                }
            }
            if (conflict || donorEpg == null || donorId == null) continue
            val saved = donorSaved
                ?: db.readEpg(playlistId, donorId)?.second
                ?: db.readEpg(playlistId, donorEpg)?.second
            for (row in named) {
                if (!savedGuideListing(db, playlistId, row).isNullOrEmpty()) continue
                if (liveEpgIds[row.id].isNullOrBlank()) {
                    liveEpgIds[row.id] = donorEpg
                    patch[row.id] = donorEpg
                }
                if (!saved.isNullOrEmpty()) {
                    db.writeEpg(playlistId, row.id, saved)
                    row.epgId?.takeIf { it.isNotBlank() && it != row.id }?.let { own ->
                        db.writeEpg(playlistId, own, saved)
                    }
                }
            }
        }
        if (patch.isEmpty()) return
        db.patchLiveEpgChannelIds(playlistId, patch)
        com.olympus.iptv.AppLog.info("Guide", "Guide ids linked ${patch.size} by stream id")
    }

    private fun savedGuideListing(
        db: CatalogDb,
        playlistId: String,
        row: CatalogDb.LiveGuideRow
    ): List<com.olympus.iptv.data.EpgProgram>? {
        db.readEpg(playlistId, row.id)?.second?.takeIf { it.isNotEmpty() }?.let { return it }
        val epg = row.epgId?.takeIf { it.isNotBlank() } ?: liveEpgIds[row.id]
        if (!epg.isNullOrBlank() && epg != row.id) {
            db.readEpg(playlistId, epg)?.second?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return null
    }

    private fun sameGuideListing(
        left: List<com.olympus.iptv.data.EpgProgram>,
        right: List<com.olympus.iptv.data.EpgProgram>
    ): Boolean {
        val a = left.firstOrNull { it.title.isNotBlank() } ?: return false
        val b = right.firstOrNull { it.title.isNotBlank() } ?: return false
        return a.title.equals(b.title, ignoreCase = true) && a.startMillis == b.startMillis
    }

    private fun absorbStoredGuideIds(db: CatalogDb, playlistId: String) {
        var after = ""
        while (true) {
            val rows = db.liveGuideRows(playlistId, after, GUIDE_PAGE)
            if (rows.isEmpty()) break
            after = rows.last().id
            for (row in rows) {
                if (!liveEpgIds[row.id].isNullOrBlank()) continue
                val stored = row.epgId?.takeIf {
                    it.isNotBlank() && !com.olympus.iptv.data.NameStrip.isDummyEpgId(it)
                } ?: continue
                liveEpgIds[row.id] = stored
            }
        }
    }

    private fun epgIdFor(channel: Channel): String? {
        val patched = liveEpgIds[channel.id]
        if (!patched.isNullOrBlank()) return patched
        return channel.epgChannelId?.takeIf {
            it.isNotBlank() && !com.olympus.iptv.data.NameStrip.isDummyEpgId(it)
        }
    }

    private fun fromGuide(channel: Channel): List<EpgProgram> {
        val index = guide
        if (index.size == 0) return emptyList()
        val epgId = epgIdFor(channel)
        val byId = index.byExact(epgId).ifEmpty { index.byExact(channel.id) }
        if (byId.isNotEmpty()) return accept(channel, byId)
        return accept(channel, index.programmesFor(channel))
    }

    private fun accept(channel: Channel, programs: List<EpgProgram>): List<EpgProgram> {
        val real = programmesFor(channel, programs)
        return if (hasListing(channel, real)) real else emptyList()
    }

    private fun guideChanged() {
        synchronized(programCacheLock) { programCache.clear() }
        quiet.clear()
        windows.evictAll()
        guideChanges.value = guideChanges.value + 1
    }

    private fun guideFailed(playlist: SavedPlaylist, unreachable: Boolean, empty: Boolean) {
        failures += 1
        val wait = when {
            empty -> 15L * 60_000L
            failures <= 1 -> 30_000L
            failures == 2 -> 60_000L
            failures == 3 -> 120_000L
            else -> 300_000L
        }
        val now = System.currentTimeMillis()
        retryAt = now + wait
        if (unreachable) downUntil = now + wait
        val why = when {
            unreachable -> "The provider is not answering"
            empty -> "The provider sent no XMLTV listings"
            else -> "The XMLTV download stopped early"
        }
        com.olympus.iptv.AppLog.info("Guide", "$why; next guide try in ${wait / 1000L}s (try $failures)")
        scheduleRetry(playlist)
    }

    private fun scheduleRetry(playlist: SavedPlaylist) {
        if (retryJob?.isActive == true) return
        retryJob = refreshScope?.launch(Dispatchers.IO) {
            var tries = 0
            while (tries < AUTO_RETRIES) {
                val wait = retryAt - System.currentTimeMillis()
                if (wait > 0L) delay(wait + 250L)
                if (System.currentTimeMillis() - guideStamp(playlist.id) < GUIDE_REFRESH_MS) return@launch
                tries += 1
                ensureXtreamGuide(playlist)
                if (System.currentTimeMillis() >= retryAt) return@launch
            }
        }
    }

    private fun isUnreachable(error: Throwable): Boolean {
        if (error is java.net.ConnectException) return true
        if (error is java.net.UnknownHostException) return true
        if (error is java.net.NoRouteToHostException) return true
        if (error is java.net.SocketTimeoutException) {
            return error.message?.contains("connect", ignoreCase = true) == true
        }
        return false
    }

    private fun askProvider(playlist: SavedPlaylist?): Boolean = false

    private class GuideStore(val total: Int, val stored: Int, val exact: Int, val named: Int)

    private suspend fun storeGuide(db: CatalogDb, playlistId: String, index: XmltvIndex.Guide): GuideStore {
        var after = ""
        var total = 0
        var stored = 0
        var exact = 0
        var named = 0
        var noId = 0
        var idMiss = 0
        val horizon = System.currentTimeMillis() + GUIDE_AHEAD_MS
        val pending = ArrayList<Pair<String, List<EpgProgram>>>(GUIDE_BATCH)
        while (true) {
            val rows = db.liveGuideRows(playlistId, after, GUIDE_PAGE)
            if (rows.isEmpty()) break
            after = rows.last().id
            for (row in rows) {
                total += 1
                val epgId = row.epgId?.takeIf {
                    it.isNotBlank() && !com.olympus.iptv.data.NameStrip.isDummyEpgId(it)
                } ?: liveEpgIds[row.id]?.takeIf {
                    it.isNotBlank() && !com.olympus.iptv.data.NameStrip.isDummyEpgId(it)
                }
                val channel = Channel(
                    id = row.id,
                    name = row.name,
                    streamUrl = "",
                    groupTitle = row.groupTitle,
                    kind = ContentKind.LIVE,
                    epgChannelId = epgId
                )
                val candidates = LinkedHashSet<String>(3)
                if (!epgId.isNullOrBlank()) candidates.add(epgId)
                if (row.id.isNotBlank()) candidates.add(row.id)
                row.streamKey?.let { if (it.isNotBlank()) candidates.add(it) }
                var programs = emptyList<com.olympus.iptv.data.EpgProgram>()
                for (id in candidates) {
                    val hit = index.byExact(id)
                    if (hit.isNotEmpty()) {
                        programs = hit
                        break
                    }
                }
                if (programs.isEmpty()) {
                    if (epgId.isNullOrBlank()) noId += 1 else idMiss += 1
                    continue
                }
                val real = programmesFor(channel, programs).mapNotNull { program ->
                    if (program.startMillis >= horizon) return@mapNotNull null
                    val detail = program.description
                    if (detail != null && detail.length > GUIDE_DETAIL_CAP) {
                        program.copy(description = detail.take(GUIDE_DETAIL_CAP))
                    } else {
                        program
                    }
                }
                if (real.isEmpty()) continue
                exact += 1
                pending.add(row.id to real)
                if (!epgId.isNullOrBlank() && epgId != row.id) pending.add(epgId to real)
                if (pending.size >= GUIDE_BATCH) {
                    db.writeGuideRows(playlistId, pending)
                    stored += pending.size
                    pending.clear()
                }
            }
            yield()
        }
        if (pending.isNotEmpty()) {
            db.writeGuideRows(playlistId, pending)
            stored += pending.size
        }
        com.olympus.iptv.AppLog.info(
            "Guide",
            "Guide id check rows=$total withListing=${exact + named} noGuideId=$noId idNotInXmltv=$idMiss"
        )
        return GuideStore(total, stored, exact, named)
    }

    private class GuideLoad(
        val programs: List<EpgProgram>,
        val pending: Pair<String, List<EpgProgram>>? = null
    )

    private suspend fun loadPrograms(
        playlist: SavedPlaylist?,
        channel: Channel,
        deferStore: Boolean = false
    ): GuideLoad {
        if (!savedGuideAllowed) return GuideLoad(emptyList())
        val key = cacheKey(playlist, channel)
        cachedPrograms(key)?.let { return GuideLoad(it) }
        val fromMemory = fromGuide(channel)
        if (fromMemory.isNotEmpty()) {
            putCache(key, fromMemory)
            return GuideLoad(fromMemory)
        }
        val playlistId = playlist?.id
        val stored = if (playlistId.isNullOrBlank()) {
            null
        } else {
            guideKeys(channel).firstNotNullOfOrNull { key -> disk?.readEpg(playlistId, key) }
        }
        val readAt = System.currentTimeMillis()
        val saved = stored?.second?.takeIf { list -> list.any { it.endMillis > readAt } }
        if (stored != null && saved != null && keepDisk(channel, saved)) {
            putCache(key, stored.second)
            val freshEnough = readAt - stored.first < STALE_MS
            val guideSaved = playlistId != null && readAt - guideStamp(playlistId) < GUIDE_REFRESH_MS
            val canRefresh = playlist?.type != PlaylistType.XTREAM || guide.size > 0 ||
                (!guideSaved && askProvider(playlist))
            if (!freshEnough && canRefresh) refreshScope?.launch { refresh(playlist, channel, key) }
            return GuideLoad(stored.second)
        }

        val mutex = inflight.getOrPut(key) { Mutex() }
        return mutex.withLock {
            cachedPrograms(key)?.let { return GuideLoad(it) }
            val chosen = choosePrograms(playlist, channel)
            if (chosen.isEmpty() && saved != null) return GuideLoad(saved)
            val programs = chosen
            val keep = keepDisk(channel, programs)
            if (keep) putCache(key, programs)
            val savedId = playlistId
            val pending = if (savedId.isNullOrBlank() || !keep) null else channel.id to programs
            if (pending != null && !deferStore && savedId != null) {
                disk?.writeEpg(savedId, channel.id, programs)
                channel.epgChannelId?.takeIf { it.isNotBlank() && it != channel.id }?.let {
                    disk?.writeEpg(savedId, it, programs)
                }
            }
            GuideLoad(programs, if (deferStore) pending else null)
        }
    }

    private suspend fun refresh(playlist: SavedPlaylist?, channel: Channel, key: String) {
        val programs = runCatching { choosePrograms(playlist, channel) }.getOrNull() ?: return
        if (!keepDisk(channel, programs)) return
        putCache(key, programs)
        val playlistId = playlist?.id ?: return
        disk?.writeEpg(playlistId, channel.id, programs)
        channel.epgChannelId?.takeIf { it.isNotBlank() && it != channel.id }?.let {
            disk?.writeEpg(playlistId, it, programs)
        }
    }

    private suspend fun choosePrograms(playlist: SavedPlaylist?, channel: Channel): List<EpgProgram> {
        val fetched = fetchPrograms(playlist, channel)
        if (fetched.isNotEmpty()) return fetched
        if (channel.kind != ContentKind.LIVE) return fetched
        val named = DummyEpg.programs(channel.name)
        return if (hasListing(channel, named)) named else emptyList()
    }

    private fun hasListing(channel: Channel, programs: List<EpgProgram>): Boolean =
        com.olympus.iptv.data.NameStrip.hasAiringListing(channel, programs)

    private fun keepDisk(channel: Channel, programs: List<EpgProgram>): Boolean {
        if (programs.isEmpty()) return false
        if (hasListing(channel, programs)) return true
        val titles = programs.map { it.title }
        return titles.any { !com.olympus.iptv.data.NameStrip.isBlankListing(it) } &&
            titles.any { !com.olympus.iptv.data.NameStrip.isChannelNameListing(it, channel.name, channel.groupTitle) }
    }

    private suspend fun fetchPrograms(playlist: SavedPlaylist?, channel: Channel): List<EpgProgram> {
        val fromMemory = fromGuide(channel)
        if (fromMemory.isNotEmpty()) return fromMemory
        val key = cacheKey(playlist, channel)
        val asked = playlist != null && askProvider(playlist) &&
            (quiet[key] ?: 0L) <= System.currentTimeMillis()
        if (asked) {
            val short = accept(channel, askStream(playlist, channel))
            if (short.isNotEmpty()) return short
            if (System.currentTimeMillis() >= downUntil) {
                if (quiet.size > QUIET_CAP) quiet.clear()
                quiet[key] = System.currentTimeMillis() + QUIET_MS
            }
        }
        val named = if (nameEpg && channel.kind == ContentKind.LIVE) {
            parsedNames[cacheKey(playlist, channel)]
        } else {
            null
        }
        if (named != null && hasListing(channel, named)) return named
        return emptyList()
    }

    suspend fun quickProviderListing(playlist: SavedPlaylist, channel: Channel): List<EpgProgram> {
        if (channel.kind != ContentKind.LIVE || channel.id.isBlank()) return emptyList()
        return kotlinx.coroutines.withTimeoutOrNull(3_000L) { askStream(playlist, channel) }.orEmpty()
    }

    private suspend fun askStream(playlist: SavedPlaylist?, channel: Channel): List<EpgProgram> {
        if (playlist == null || System.currentTimeMillis() < downUntil) return emptyList()
        return shortEpgGate.withPermit {
            if (System.currentTimeMillis() < downUntil) return@withPermit emptyList()
            try {
                xtreamClient.getShortEpg(playlist, channel.id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                if (isUnreachable(error) && System.currentTimeMillis() >= downUntil) {
                    downUntil = System.currentTimeMillis() + 60_000L
                    com.olympus.iptv.AppLog.info("Guide", "The provider is not answering; pausing guide requests for 60s")
                }
                emptyList()
            }
        }
    }

    private fun programmesFor(channel: Channel, programs: List<EpgProgram>): List<EpgProgram> {
        if (programs.isEmpty()) return programs
        val now = System.currentTimeMillis()
        val real = programs.filter { !com.olympus.iptv.data.NameStrip.isBlankListing(it.title) }
        if (real.isEmpty()) return emptyList()
        val current = real.filter { it.contains(now) }.map { it.title.trim().lowercase() }.distinct()
        if (current.size <= 1) return real
        val matched = real.filter { belongsTo(channel, it) }
        return matched.ifEmpty { real }
    }

    private fun belongsTo(channel: Channel, program: EpgProgram): Boolean {
        val slot = slotNumber(channel.name) ?: return false
        val hay = "${program.title} ${program.description.orEmpty()}"
        return Regex("(?i)(^|\\D)${Regex.escape(slot)}(\\D|$)").containsMatchIn(hay)
    }

    private fun slotNumber(name: String): String? {
        val head = name.substringBefore(':').substringBefore('|').trim()
        return Regex("(\\d{1,4})\\s*$").find(head)?.groupValues?.get(1)
    }

    fun rememberedUpcoming(playlist: SavedPlaylist, channel: Channel): List<EpgProgram>? {
        val list = cachedPrograms(cacheKey(playlist, channel)) ?: return null
        val now = System.currentTimeMillis()
        val upcoming = list.filter { it.endMillis > now }
        return upcoming.takeIf { it.isNotEmpty() }
    }

    private fun cachedPrograms(key: String): List<EpgProgram>? =
        synchronized(programCacheLock) { programCache[key] }

    private fun putCache(key: String, programs: List<EpgProgram>) {
        val now = System.currentTimeMillis()
        val dressed = programs.map { EpgTiming.dress(it, now) }
        synchronized(programCacheLock) {
            programCache[key] = dressed
            trimProgramCacheLocked()
        }
    }

    private fun trimProgramCache() {
        synchronized(programCacheLock) { trimProgramCacheLocked() }
    }

    private fun trimProgramCacheLocked() {
        val over = programCache.size - CACHE_CAP
        if (over <= 0) return
        val drop = over + CACHE_CAP / 4
        var removed = 0
        while (removed < drop && programCache.isNotEmpty()) {
            programCache.remove(programCache.entries.first().key)
            removed += 1
        }
    }

    fun trimForPressure() {
        windows.evictAll()
        synchronized(programCacheLock) { programCache.clear() }
        parsedNames.clear()
    }

    private fun trimParsedNames() {
        val over = parsedNames.size - PARSED_NAMES_CAP
        if (over <= 0) return
        val drop = over + PARSED_NAMES_CAP / 5
        val keys = parsedNames.keys.take(drop)
        for (key in keys) parsedNames.remove(key)
    }

    private fun cacheKey(playlist: SavedPlaylist?, channel: Channel): String {
        return "${playlist?.id.orEmpty()}::${channel.id}"
    }

    fun forget(playlistId: String, channelIds: Collection<String>) {
        if (channelIds.isEmpty()) return
        for (id in channelIds) {
            val key = "$playlistId::$id"
            synchronized(programCacheLock) { programCache.remove(key) }
            parsedNames.remove(key)
        }
        windows.evictAll()
    }

    fun evictExpired(now: Long = System.currentTimeMillis()) {
        windows.evictAll()
        synchronized(programCacheLock) {
            programCache.entries.removeIf { (_, list) ->
                list.isEmpty() || list.none { it.endMillis > now }
            }
        }
    }

    private companion object {
        private const val STALE_MS = 30L * 60L * 1000L
        private const val CACHE_CAP = 256
        private const val PARSED_NAMES_CAP = 2_000
        private const val GUIDE_REFRESH_MS = 30L * 60L * 1000L
        private const val GUIDE_AHEAD_MS = 30L * 60L * 60L * 1000L
        private const val GUIDE_DETAIL_CAP = 400
        private const val QUIET_MS = 30L * 60L * 1000L
        private const val QUIET_CAP = 4_000
        private const val GUIDE_PAGE = 1_000
        private const val GUIDE_BATCH = 250
        private const val PROVIDER_FALLBACK = 12
        private const val AUTO_RETRIES = 12
    }
}
