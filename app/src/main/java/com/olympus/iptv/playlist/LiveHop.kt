package com.olympus.iptv.playlist

import com.olympus.iptv.AppLog
import com.olympus.iptv.ui.player.PlaybackTrace
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Dispatcharr can answer a live open with a redirect to the provider.
 * Resolving that hop before the player starts lets playback open the
 * provider directly and warm that host while the activity is still coming up.
 */
object LiveHop {
    private const val CACHE_MS = 25_000L
    private const val MAX_HOPS = 3
    private val xtreamLive = Regex(
        """/live/[^/]+/[^/]+/[^/?#]+\.(?:ts|m3u8)$""",
        RegexOption.IGNORE_CASE
    )

    data class Probe(val code: Int, val location: String?)

    data class Hop(
        val requestUrl: String,
        val playUrl: String,
        val hopHost: String,
        val finalHost: String,
        val redirected: Boolean,
        val resolveMs: Long
    )

    fun interface ProbeClient {
        fun probe(url: String): Probe
    }

    private data class CacheEntry(val hop: Hop, val expiresAt: Long)

    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val inflight = ConcurrentHashMap<String, Any>()

    @Volatile
    internal var client: ProbeClient = OkHttpProbe

    internal fun resetClient() {
        client = OkHttpProbe
    }

    fun prefetch(url: String) {
        if (!shouldProbe(url)) return
        if (cached(url) != null) return
        if (inflight.containsKey(url)) return
        Thread({
            runCatching { lookup(url) }.let { }
        }, "live-hop").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }.start()
    }

    fun prefetch(urls: List<String>) {
        urls.asSequence().filter { it.isNotBlank() }.distinct().take(4).forEach { prefetch(it) }
    }

    fun ready(url: String): String = cached(url)?.playUrl ?: url

    fun resolve(url: String, waitMs: Long = -1L): String {
        cached(url)?.let { return it.playUrl }
        if (!shouldProbe(url)) return url
        if (waitMs == 0L) {
            prefetch(url)
            return ready(url)
        }
        if (waitMs > 0L) {
            prefetch(url)
            val deadline = System.currentTimeMillis() + waitMs
            while (System.currentTimeMillis() < deadline) {
                cached(url)?.let { return it.playUrl }
                try {
                    Thread.sleep(10L)
                } catch (_: InterruptedException) {
                    break
                }
            }
            return ready(url)
        }
        return lookup(url)?.playUrl ?: url
    }

    fun invalidate(url: String) {
        if (url.isBlank()) return
        cache.remove(url)
        cache.entries.removeIf { it.value.hop.playUrl == url }
    }

    fun clear() {
        cache.clear()
        inflight.clear()
    }

    internal fun shouldProbe(url: String): Boolean {
        if (url.isBlank()) return false
        if (com.olympus.iptv.BuildConfig.IS_MOBILE_BUILD) return false
        val path = url.substringBefore('?').substringBefore('#')
        if (!path.startsWith("http://") && !path.startsWith("https://")) return false
        if (DispatcharrLive.stayOnHost(url)) return false
        return xtreamLive.containsMatchIn(path)
    }

    internal fun absoluteLocation(base: String, location: String): String? {
        val trimmed = location.trim()
        if (trimmed.isEmpty()) return null
        return runCatching { URI(base).resolve(trimmed).toString() }.getOrNull()
            ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
    }

    internal fun isRedirect(code: Int): Boolean =
        code == 301 || code == 302 || code == 303 || code == 307 || code == 308

    private fun cached(url: String): Hop? {
        val hit = cache[url] ?: return null
        if (hit.expiresAt <= System.currentTimeMillis()) {
            cache.remove(url, hit)
            return null
        }
        return hit.hop
    }

    private fun lookup(url: String): Hop? {
        cached(url)?.let { return it }
        val lock = inflight.getOrPut(url) { Any() }
        synchronized(lock) {
            cached(url)?.let { return it }
            val started = System.currentTimeMillis()
            val hop = follow(url, started)
            cache[url] = CacheEntry(hop, System.currentTimeMillis() + CACHE_MS)
            inflight.remove(url, lock)
            warmFinal(hop)
            AppLog.info(
                "Player",
                "Live hop ${PlaybackTrace.streamHint(hop.requestUrl)} " +
                    "final=${hop.finalHost} redirected=${hop.redirected} resolveMs=${hop.resolveMs}"
            )
            return hop
        }
    }

    private fun follow(url: String, started: Long): Hop {
        val hopHost = hostOf(url)
        var current = url
        var redirected = false
        repeat(MAX_HOPS) {
            val probe = runCatching { client.probe(current) }.getOrNull() ?: return Hop(
                requestUrl = url,
                playUrl = url,
                hopHost = hopHost,
                finalHost = hopHost,
                redirected = false,
                resolveMs = System.currentTimeMillis() - started
            )
            if (!isRedirect(probe.code)) {
                return Hop(
                    requestUrl = url,
                    playUrl = if (redirected) current else url,
                    hopHost = hopHost,
                    finalHost = hostOf(current).ifBlank { hopHost },
                    redirected = redirected,
                    resolveMs = System.currentTimeMillis() - started
                )
            }
            val next = absoluteLocation(current, probe.location.orEmpty()) ?: return Hop(
                requestUrl = url,
                playUrl = url,
                hopHost = hopHost,
                finalHost = hopHost,
                redirected = false,
                resolveMs = System.currentTimeMillis() - started
            )
            if (next == current) {
                return Hop(
                    requestUrl = url,
                    playUrl = url,
                    hopHost = hopHost,
                    finalHost = hopHost,
                    redirected = false,
                    resolveMs = System.currentTimeMillis() - started
                )
            }
            current = next
            redirected = true
            if (hostOf(current).isNotBlank() && hostOf(current) != hopHost) {
                return Hop(
                    requestUrl = url,
                    playUrl = current,
                    hopHost = hopHost,
                    finalHost = hostOf(current),
                    redirected = true,
                    resolveMs = System.currentTimeMillis() - started
                )
            }
        }
        return Hop(
            requestUrl = url,
            playUrl = current,
            hopHost = hopHost,
            finalHost = hostOf(current).ifBlank { hopHost },
            redirected = redirected,
            resolveMs = System.currentTimeMillis() - started
        )
    }

    private fun warmFinal(hop: Hop) {
        if (hop.finalHost.isBlank()) return
        HttpClients.warmDns(listOf(hop.finalHost))
    }

    private fun hostOf(url: String): String =
        runCatching { URI(url).host.orEmpty() }.getOrDefault("")

    private object OkHttpProbe : ProbeClient {
        private val http: OkHttpClient by lazy {
            HttpClients.stream.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(2, TimeUnit.SECONDS)
                .callTimeout(2, TimeUnit.SECONDS)
                .build()
        }

        override fun probe(url: String): Probe {
            val request = Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", "Olympus-IPTV")
                .header("Range", "bytes=0-0")
                .build()
            http.newCall(request).execute().use { response ->
                return Probe(response.code, response.header("Location"))
            }
        }
    }
}
