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

class EpgRepository(
    private val xtreamClient: XtreamClient = XtreamClient(XtreamClient.sharedHttp),
    xmltvByChannel: Map<String, List<EpgProgram>> = emptyMap()
) {
    private var guide = XmltvIndex.Guide.from(xmltvByChannel)
    private val cache = ConcurrentHashMap<String, List<EpgProgram>>()
    private val windows = LruCache<String, List<EpgProgram>>(512)
    private val parsedNames = ConcurrentHashMap<String, List<EpgProgram>>()
    private val inflight = ConcurrentHashMap<String, Mutex>()
    private val shortEpgGate = Semaphore(4)
    private val guideLock = Mutex()
    private val guideStamps = ConcurrentHashMap<String, Long>()
    private val guideChanges = MutableStateFlow(0)
    private var disk: CatalogDb? = null
    private var refreshScope: kotlinx.coroutines.CoroutineScope? = null
    @Volatile private var nameEpg = false
    @Volatile private var retryAt = 0L
    @Volatile private var downUntil = 0L
    @Volatile private var failures = 0
    @Volatile private var retryJob: Job? = null
    private val quiet = ConcurrentHashMap<String, Long>()
    private val liveEpgIds = ConcurrentHashMap<String, String>()
    private val storeDispatcher by lazy {
        java.util.concurrent.Executors.newSingleThreadExecutor { task ->
            Thread(task, "guide-store").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }.asCoroutineDispatcher()
    }

    val guideEpoch: StateFlow<Int> get() = guideChanges

    fun guideInMemory(): Boolean = guide.size > 0

    fun attach(db: CatalogDb, scope: kotlinx.coroutines.CoroutineScope) {
        disk = db
        refreshScope = scope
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
            cache.entries.removeIf { it.value.isEmpty() }
        } else {
            parsedNames.clear()
            cache.clear()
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
        cache.entries.removeIf { it.key.startsWith(prefix) && it.value.isEmpty() }
        trimCache()
        trimParsedNames()
    }

    suspend fun nowNext(
        playlist: SavedPlaylist?,
        channel: Channel
    ): EpgNowNext = withContext(Dispatchers.IO) {
            val programs = loadPrograms(playlist, channel).programs
            EpgUtils.nowNext(programs)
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
        return rows.toMap()
    }

    fun warmupXtreamGuide(playlist: SavedPlaylist) {
        if (playlist.type != PlaylistType.XTREAM) return
        if (guideLock.isLocked) return
        val now = System.currentTimeMillis()
        if (now < retryAt) return
        val known = guideStamps[playlist.id]
        if (known != null && now - known < GUIDE_REFRESH_MS) return
        refreshScope?.launch(Dispatchers.IO) { ensureXtreamGuide(playlist) }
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
        if (playlist.type != PlaylistType.XTREAM) return
        val published = guideLock.withLock {
            val started = System.currentTimeMillis()
            if (started < retryAt) return@withLock null
            if (started - guideStamp(playlist.id) < GUIDE_REFRESH_MS) return@withLock null
            val db = disk
            if (db != null) {
                rememberEpgIds(playlist.id)
                if (liveEpgIds.isEmpty()) {
                    val ids = xtreamClient.fetchLiveEpgIds(playlist)
                    if (ids.isNotEmpty()) {
                        liveEpgIds.putAll(ids)
                        db.patchLiveEpgChannelIds(playlist.id, ids)
                    }
                }
            }
            if (liveEpgIds.isEmpty()) {
                com.olympus.iptv.AppLog.info(
                    "Guide",
                    "No guide ids yet; visible channels use the short guide"
                )
                return@withLock null
            }
            val keep = HashSet<String>(liveEpgIds.size * 2)
            for (epgId in liveEpgIds.values) {
                if (epgId.isBlank()) continue
                keep.add(epgId)
                keep.add(XmltvIndex.foldKey(epgId))
            }
            val fetched = try {
                xtreamClient.fetchXmltv(playlist, keep)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                guideFailed(playlist, unreachable = isUnreachable(error), empty = false)
                return@withLock null
            }
            if (fetched.isEmpty()) {
                guideFailed(playlist, unreachable = false, empty = true)
                return@withLock null
            }
            failures = 0
            retryAt = 0L
            downUntil = 0L
            val index = XmltvIndex.Guide.from(fetched, indexNames = false)
            val now = System.currentTimeMillis()
            guide = index
            guideStamps[playlist.id] = now
            guideChanged()
            now to index
        } ?: return
        val (now, index) = published
        val db = disk ?: return
        val result = runCatching {
            withContext(storeDispatcher) { storeGuide(db, playlist.id, index) }
        }.onFailure { error ->
            if (error is CancellationException) throw error
            com.olympus.iptv.AppLog.error("Guide", "Saving the guide on the device failed", error)
        }.getOrNull()
        if (result == null || result.stored == 0) {
            com.olympus.iptv.AppLog.info("Guide", "Guide kept in memory; nothing was saved on the device")
            return
        }
        db.saveGuideStamp(playlist.id, now)
        guide = XmltvIndex.Guide.EMPTY
        val secs = (System.currentTimeMillis() - now) / 1000L
        com.olympus.iptv.AppLog.info(
            "Guide",
            "Guide saved for ${result.stored}/${result.total} live channels " +
                "(1:1 ids=${result.exact}, by name=${result.named}) in ${secs}s"
        )
        guideChanged()
    }

    private fun rememberEpgIds(playlistId: String) {
        if (liveEpgIds.isNotEmpty()) return
        val ids = disk?.liveEpgIds(playlistId) ?: return
        if (ids.isNotEmpty()) liveEpgIds.putAll(ids)
    }

    private fun epgIdFor(channel: Channel): String? {
        val patched = liveEpgIds[channel.id]
        if (!patched.isNullOrBlank()) return patched
        return channel.epgChannelId?.takeIf { it.isNotBlank() }
    }

    private fun fromGuide(channel: Channel): List<EpgProgram> {
        val index = guide
        if (index.size == 0) return emptyList()
        val byId = index.byExact(epgIdFor(channel)).ifEmpty { index.byExact(channel.id) }
        val exact = accept(channel, byId)
        if (exact.isNotEmpty()) return exact
        return accept(channel, index.programmesFor(channel))
    }

    private fun accept(channel: Channel, programs: List<EpgProgram>): List<EpgProgram> {
        val real = programmesFor(channel, programs)
        return if (hasListing(channel, real)) real else emptyList()
    }

    private fun guideChanged() {
        cache.clear()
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

    private fun askProvider(playlist: SavedPlaylist?): Boolean {
        if (playlist?.type != PlaylistType.XTREAM) return false
        return System.currentTimeMillis() >= downUntil
    }

    private class GuideStore(val total: Int, val stored: Int, val exact: Int, val named: Int)

    private suspend fun storeGuide(db: CatalogDb, playlistId: String, index: XmltvIndex.Guide): GuideStore {
        var after = ""
        var total = 0
        var stored = 0
        var exact = 0
        var named = 0
        val horizon = System.currentTimeMillis() + GUIDE_AHEAD_MS
        val pending = ArrayList<Pair<String, List<EpgProgram>>>(GUIDE_BATCH)
        while (true) {
            val rows = db.liveGuideRows(playlistId, after, GUIDE_PAGE)
            if (rows.isEmpty()) break
            after = rows.last().id
            for (row in rows) {
                total += 1
                val channel = Channel(
                    id = row.id,
                    name = row.name,
                    streamUrl = "",
                    groupTitle = row.groupTitle,
                    kind = ContentKind.LIVE,
                    epgChannelId = row.epgId
                )
                val epgId = row.epgId?.takeIf {
                    it.isNotBlank() && !com.olympus.iptv.data.NameStrip.isDummyEpgId(it)
                }
                var programs = index.byExact(epgId)
                val oneToOne = programs.isNotEmpty()
                if (!oneToOne) programs = index.programmesFor(channel)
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
                if (oneToOne) exact += 1 else named += 1
                pending.add(row.id to real)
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
        val key = cacheKey(playlist, channel)
        cache[key]?.let { return GuideLoad(it) }
        val fromMemory = fromGuide(channel)
        if (fromMemory.isNotEmpty()) {
            putCache(key, fromMemory)
            return GuideLoad(fromMemory)
        }
        val playlistId = playlist?.id
        val stored = if (playlistId.isNullOrBlank()) {
            null
        } else {
            disk?.readEpg(playlistId, channel.id)
                ?: channel.epgChannelId?.takeIf { it != channel.id }?.let { disk?.readEpg(playlistId, it) }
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
            cache[key]?.let { return GuideLoad(it) }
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

    private fun putCache(key: String, programs: List<EpgProgram>) {
        val now = System.currentTimeMillis()
        cache[key] = programs.map { EpgTiming.dress(it, now) }
        trimCache()
    }

    fun trimForPressure() {
        windows.evictAll()
        cache.clear()
        parsedNames.clear()
    }

    private fun trimCache() {
        val over = cache.size - CACHE_CAP
        if (over <= 0) return
        val drop = over + CACHE_CAP / 4
        val keys = cache.keys.take(drop)
        for (key in keys) cache.remove(key)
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
            cache.remove(key)
            parsedNames.remove(key)
        }
        windows.evictAll()
    }

    fun evictExpired(now: Long = System.currentTimeMillis()) {
        windows.evictAll()
        cache.entries.removeIf { (_, list) ->
            list.isEmpty() || list.none { it.endMillis > now }
        }
    }

    private companion object {
        private const val STALE_MS = 30L * 60L * 1000L
        private const val CACHE_CAP = 256
        private const val PARSED_NAMES_CAP = 2_000
        private const val GUIDE_REFRESH_MS = 6L * 60L * 60L * 1000L
        private const val GUIDE_AHEAD_MS = 30L * 60L * 60L * 1000L
        private const val GUIDE_DETAIL_CAP = 400
        private const val QUIET_MS = 30L * 60L * 1000L
        private const val QUIET_CAP = 4_000
        private const val GUIDE_PAGE = 1_000
        private const val GUIDE_BATCH = 250
        private const val AUTO_RETRIES = 12
    }
}
