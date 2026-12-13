package com.olympus.iptv.playlist

import com.olympus.iptv.data.Channel
import com.olympus.iptv.data.ContentKind
import com.olympus.iptv.data.EpgNowNext
import com.olympus.iptv.data.EpgProgram
import com.olympus.iptv.data.PlaylistType
import com.olympus.iptv.data.SavedPlaylist
import com.olympus.iptv.ui.browse.EpgTiming
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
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
    private var xmltv = xmltvByChannel
    private var xmltvFolded = foldXmltv(xmltvByChannel)
    private val cache = ConcurrentHashMap<String, List<EpgProgram>>()
    private val windows = LruCache<String, List<EpgProgram>>(512)
    private val parsedNames = ConcurrentHashMap<String, List<EpgProgram>>()
    private val inflight = ConcurrentHashMap<String, Mutex>()
    private val shortEpgGate = Semaphore(4)
    private var disk: CatalogDb? = null
    private var refreshScope: kotlinx.coroutines.CoroutineScope? = null
    @Volatile private var nameEpg = false
    @Volatile private var xmltvTries = 0

    fun attach(db: CatalogDb, scope: kotlinx.coroutines.CoroutineScope) {
        disk = db
        refreshScope = scope
    }

    fun useXmltv(map: Map<String, List<EpgProgram>>) {
        if (map.isEmpty()) return
        xmltv = map
        xmltvFolded = foldXmltv(map)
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
        ensureXtreamGuide(playlist)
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
        return rows.toMap()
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
        if (xmltv.isNotEmpty() || xmltvTries >= XMLTV_TRIES) return
        xmltvTries += 1
        val map = runCatching { xtreamClient.fetchXmltv(playlist) }.getOrDefault(emptyMap())
        if (map.isNotEmpty()) {
            useXmltv(map)
        } else {
            com.olympus.iptv.AppLog.info("Guide", "XMLTV guide was empty (try $xmltvTries)")
        }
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
        val playlistId = playlist?.id
        val stored = if (playlistId.isNullOrBlank()) {
            null
        } else {
            disk?.readEpg(playlistId, channel.id)
                ?: channel.epgChannelId?.takeIf { it != channel.id }?.let { disk?.readEpg(playlistId, it) }
        }
        if (stored != null && hasListing(channel, stored.second)) {
            putCache(key, stored.second)
            val freshEnough = System.currentTimeMillis() - stored.first < STALE_MS
            if (!freshEnough) refreshScope?.launch { refresh(playlist, channel, key) }
            return GuideLoad(stored.second)
        }

        val mutex = inflight.getOrPut(key) { Mutex() }
        return mutex.withLock {
            cache[key]?.let { return GuideLoad(it) }
            val programs = choosePrograms(playlist, channel)
            if (hasListing(channel, programs)) putCache(key, programs)
            val storeId = channel.id
            val savedId = playlistId
            val pending = if (savedId.isNullOrBlank() || !hasListing(channel, programs)) null else storeId to programs
            if (pending != null && !deferStore && savedId != null) disk?.writeEpg(savedId, storeId, programs)
            GuideLoad(programs, if (deferStore) pending else null)
        }
    }

    private suspend fun refresh(playlist: SavedPlaylist?, channel: Channel, key: String) {
        val programs = runCatching { choosePrograms(playlist, channel) }.getOrNull() ?: return
        if (!hasListing(channel, programs)) return
        putCache(key, programs)
        val playlistId = playlist?.id ?: return
        disk?.writeEpg(playlistId, channel.id, programs)
    }

    private suspend fun choosePrograms(playlist: SavedPlaylist?, channel: Channel): List<EpgProgram> {
        val fetched = fetchPrograms(playlist, channel)
        if (channel.kind != ContentKind.LIVE) return fetched
        if (hasListing(channel, fetched)) return fetched
        val named = DummyEpg.programs(channel.name)
        return if (hasListing(channel, named)) named else emptyList()
    }

    private fun hasListing(channel: Channel, programs: List<EpgProgram>): Boolean =
        com.olympus.iptv.data.NameStrip.hasAiringListing(channel, programs)

    private suspend fun fetchPrograms(playlist: SavedPlaylist?, channel: Channel): List<EpgProgram> {
        val epgId = channel.epgChannelId ?: channel.id
        val fromGuide = programmesFor(channel, xmltv[epgId]
            ?: xmltv[channel.id]
            ?: xmltvFolded[epgId.lowercase()]
            ?: xmltvFolded[channel.id.lowercase()]
            ?: emptyList())
        if (hasListing(channel, fromGuide)) return fromGuide
        val short = if (playlist?.type == PlaylistType.XTREAM) {
            programmesFor(channel, shortEpgGate.withPermit {
                runCatching { xtreamClient.getShortEpg(playlist, channel.id) }.getOrDefault(emptyList())
            })
        } else {
            emptyList()
        }
        if (hasListing(channel, short)) return short
        val named = if (nameEpg && channel.kind == ContentKind.LIVE) {
            parsedNames[cacheKey(playlist, channel)]
        } else {
            null
        }
        if (named != null && hasListing(channel, named)) return named
        return named ?: emptyList()
    }

    private fun programmesFor(channel: Channel, programs: List<EpgProgram>): List<EpgProgram> {
        if (programs.isEmpty()) return programs
        val now = System.currentTimeMillis()
        val real = programs.filter { !com.olympus.iptv.data.NameStrip.isBlankListing(it.title) }
        if (real.isEmpty()) return emptyList()
        val current = real.filter { it.contains(now) }.map { it.title.trim().lowercase() }.distinct()
        if (current.size <= 1) return real
        val matched = real.filter { belongsTo(channel, it) }
        return matched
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

    private fun foldXmltv(map: Map<String, List<EpgProgram>>): Map<String, List<EpgProgram>> {
        if (map.isEmpty()) return emptyMap()
        val folded = HashMap<String, List<EpgProgram>>(map.size)
        for ((key, programs) in map) folded.putIfAbsent(key.lowercase(), programs)
        return folded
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
        private const val XMLTV_TRIES = 3
    }
}
