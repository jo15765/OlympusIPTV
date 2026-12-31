package com.olympus.iptv.playlist

import com.olympus.iptv.AppLog
import com.olympus.iptv.data.Channel
import com.olympus.iptv.data.PlaylistType
import com.olympus.iptv.data.SavedPlaylist
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Keeps the Xtream login on screen. The cloud catalog carries each
 * Dispatcharr channel UUID, so live playback can use
 * `/proxy/ts/stream/<uuid>` without a Dispatcharr API login on the device.
 * A silent or failed start asks the cloud to walk the next upstream.
 */
object DispatcharrLive {
    private val xtreamLiveId = Regex(
        """/live/[^/]+/[^/]+/([^/?#]+)""",
        RegexOption.IGNORE_CASE
    )

    private data class Session(
        val host: String,
        val playlistId: String,
        val detected: Boolean,
        val access: String?,
        val byChannelId: Map<String, String>,
        val tvgByChannelId: Map<String, String> = emptyMap()
    )

    private val sessions = ConcurrentHashMap<String, Session>()
    private val preparing = ConcurrentHashMap<String, AtomicBoolean>()
    @Volatile
    var mapLoader: ((SavedPlaylist) -> Map<String, String>)? = null
    @Volatile
    var cloudWalk: ((SavedPlaylist, Channel) -> Boolean)? = null

    fun awaitReady(playlist: SavedPlaylist?, timeoutMs: Long = 1_500L) {
        if (playlist == null || playlist.type != PlaylistType.XTREAM) return
        ensure(playlist)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val session = sessions[key(playlist)]
            if (session != null && (!session.detected || session.byChannelId.isNotEmpty())) return
            if (session != null && preparing[key(playlist)]?.get() != true) return
            try {
                Thread.sleep(40L)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    fun ensure(playlist: SavedPlaylist?) {
        if (playlist == null || playlist.type != PlaylistType.XTREAM) return
        val host = HostRoute.host(playlist).ifBlank { playlist.xtreamHost?.trim().orEmpty() }
        if (host.isBlank()) return
        val key = key(playlist)
        val existing = sessions[key]
        if (existing != null && (!existing.detected || existing.byChannelId.isNotEmpty())) return
        val gate = preparing.getOrPut(key) { AtomicBoolean(false) }
        if (!gate.compareAndSet(false, true)) return
        Thread({
            runCatching { prepare(playlist) }
                .onFailure { AppLog.error("Dispatcharr", "Dispatcharr setup failed", it) }
            gate.set(false)
        }, "dispatcharr-live").apply {
            isDaemon = true
            start()
        }
    }

    fun rememberCloudMap(playlist: SavedPlaylist, channels: List<Channel>) {
        if (playlist.type != PlaylistType.XTREAM) return
        val mapped = LinkedHashMap<String, String>()
        val tvg = LinkedHashMap<String, String>()
        for (channel in channels) {
            val uuid = channel.dispatcharrUuid?.trim().orEmpty()
            if (channel.id.isBlank() || uuid.isBlank()) continue
            mapped[channel.id] = uuid
            channel.epgChannelId?.takeIf { it.isNotBlank() }?.let { tvg[channel.id] = it }
        }
        if (mapped.isEmpty()) return
        val host = DispatcharrClient.normalizeHost(HostRoute.host(playlist).ifBlank { playlist.xtreamHost.orEmpty() })
        if (host.isBlank()) return
        val key = key(playlist)
        val prior = sessions[key]
        sessions[key] = Session(
            host,
            playlist.id,
            detected = true,
            access = prior?.access,
            byChannelId = mapped,
            tvgByChannelId = if (tvg.isEmpty()) prior?.tvgByChannelId.orEmpty() else tvg
        )
        AppLog.info("Dispatcharr", "Dispatcharr proxy map ready from the cloud catalog for ${mapped.size} channels")
    }

    fun prepare(playlist: SavedPlaylist) {
        if (playlist.type != PlaylistType.XTREAM) return
        val host = DispatcharrClient.normalizeHost(HostRoute.host(playlist).ifBlank { playlist.xtreamHost.orEmpty() })
        if (host.isBlank()) return
        val key = key(playlist)
        val saved = mapLoader?.invoke(playlist).orEmpty()
        if (saved.isNotEmpty()) {
            sessions[key] = Session(host, playlist.id, detected = true, access = null, byChannelId = saved)
            AppLog.info("Dispatcharr", "Dispatcharr proxy map ready from the cloud catalog for ${saved.size} channels")
            return
        }
        val detected = DispatcharrClient.looksLikeDispatcharr(host)
        sessions[key] = Session(host, playlist.id, detected = detected, access = null, byChannelId = emptyMap())
        if (detected) {
            AppLog.info("Dispatcharr", "Host is Dispatcharr; waiting for the cloud catalog UUID map")
        }
    }

    fun rememberUuid(playlist: SavedPlaylist, channelId: String, uuid: String) {
        if (playlist.type != PlaylistType.XTREAM || channelId.isBlank() || uuid.isBlank()) return
        val host = DispatcharrClient.normalizeHost(HostRoute.host(playlist).ifBlank { playlist.xtreamHost.orEmpty() })
        if (host.isBlank()) return
        val key = key(playlist)
        val prior = sessions[key]
        val mapped = LinkedHashMap(prior?.byChannelId.orEmpty())
        mapped[channelId] = uuid
        sessions[key] = Session(
            host,
            playlist.id,
            detected = true,
            access = prior?.access,
            byChannelId = mapped,
            tvgByChannelId = prior?.tvgByChannelId.orEmpty()
        )
    }

    fun rewrite(url: String, playlist: SavedPlaylist?): String {
        if (url.isBlank() || playlist == null || playlist.type != PlaylistType.XTREAM) return url
        val session = sessions[key(playlist)] ?: return url
        if (session.byChannelId.isEmpty()) return url
        val channelId = streamId(url) ?: return url
        val uuid = session.byChannelId[channelId] ?: return url
        return DispatcharrClient.proxyUrl(session.host, uuid)
    }

    fun stayOnHost(url: String): Boolean {
        if (url.isBlank()) return false
        if (DispatcharrClient.isProxyUrl(url)) return true
        val host = hostOf(url)
        if (host.isBlank()) return false
        return sessions.values.any { session ->
            session.detected && hostOf(session.host).equals(host, ignoreCase = true)
        }
    }

    fun apiReady(playlist: SavedPlaylist?): Boolean {
        if (playlist == null || playlist.type != PlaylistType.XTREAM) return false
        prepareIfNeeded(playlist)
        return !sessions[key(playlist)]?.access.isNullOrBlank()
    }

    fun fetchEpgGrid(playlist: SavedPlaylist): Map<String, List<com.olympus.iptv.data.EpgProgram>> {
        if (playlist.type != PlaylistType.XTREAM) return emptyMap()
        prepareIfNeeded(playlist)
        val session = sessions[key(playlist)] ?: return emptyMap()
        val access = session.access ?: return emptyMap()
        val body = DispatcharrClient.fetchGrid(session.host, access, session.byChannelId.keys.toList())
            ?: return emptyMap()
        val parsed = DispatcharrEpg.parse(body)
        if (parsed.isEmpty() || session.tvgByChannelId.isEmpty()) return parsed
        val out = LinkedHashMap(parsed)
        for ((channelId, tvgId) in session.tvgByChannelId) {
            val programs = parsed[tvgId] ?: parsed[channelId] ?: continue
            out.putIfAbsent(channelId, programs)
            out.putIfAbsent(tvgId, programs)
        }
        return out
    }

    fun walk(channel: Channel, playlist: SavedPlaylist?): Boolean {
        if (playlist == null || playlist.type != PlaylistType.XTREAM) return false
        if (channel.kind != com.olympus.iptv.data.ContentKind.LIVE || !channel.seriesId.isNullOrBlank()) return false
        prepareIfNeeded(playlist)
        val session = sessions[key(playlist)]
        val access = session?.access
        if (!access.isNullOrBlank() && session != null) {
            val uuid = session.byChannelId[channel.id]
            val key = uuid ?: channel.id
            val switched = DispatcharrClient.nextStream(session.host, access, key)
            if (switched) {
                AppLog.info("Dispatcharr", "Walked the next Dispatcharr stream for channel ${channel.id}")
            }
            if (switched) return true
        }
        val walked = cloudWalk?.invoke(playlist, channel) == true
        if (walked) {
            AppLog.info("Dispatcharr", "Walked the next Dispatcharr stream through the cloud for channel ${channel.id}")
        }
        return walked
    }

    fun clear() {
        sessions.clear()
        preparing.clear()
    }

    internal fun seed(
        playlist: SavedPlaylist,
        detected: Boolean,
        access: String?,
        map: Map<String, String>,
        tvg: Map<String, String> = emptyMap()
    ) {
        val host = DispatcharrClient.normalizeHost(playlist.xtreamHost.orEmpty())
        sessions[key(playlist)] = Session(host, playlist.id, detected, access, map, tvg)
    }

    private fun prepareIfNeeded(playlist: SavedPlaylist) {
        if (!sessions.containsKey(key(playlist))) prepare(playlist)
    }

    private fun streamId(url: String): String? {
        val path = url.substringBefore('?').substringBefore('#')
        val raw = xtreamLiveId.find(path)?.groupValues?.getOrNull(1) ?: return null
        return raw.substringBefore('.').takeIf { it.isNotBlank() }
    }

    private fun key(playlist: SavedPlaylist): String =
        playlist.id + "\n" + DispatcharrClient.normalizeHost(HostRoute.host(playlist).ifBlank { playlist.xtreamHost.orEmpty() })

    private fun hostOf(url: String): String =
        runCatching { URI(url).host.orEmpty() }.getOrDefault("")
}
