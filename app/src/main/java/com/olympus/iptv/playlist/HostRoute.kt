package com.olympus.iptv.playlist

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.olympus.iptv.data.SavedPlaylist
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

internal object HostRoute {
    @Volatile private var app: Context? = null
    private val lanByPlaylist = ConcurrentHashMap<String, String>()
    private val lanReachable = ConcurrentHashMap<String, Pair<Boolean, Long>>()

    fun attach(context: Context) {
        app = context.applicationContext
    }

    fun remember(playlist: SavedPlaylist?, host: String?) {
        val id = playlist?.id ?: return
        val clean = host?.trim().orEmpty()
        if (clean.isBlank() || !isPrivateHost(clean)) return
        lanByPlaylist[id] = clean
        app?.getSharedPreferences("olympus_host_route", Context.MODE_PRIVATE)
            ?.edit()
            ?.putString(id, clean)
            ?.apply()
    }

    fun rewrite(url: String, playlist: SavedPlaylist?): String {
        if (url.isBlank() || playlist == null) return url
        rememberFromUrl(playlist, url)
        val lan = lanHost(playlist) ?: return url
        if (!onWifi() || !reachable(lan, portOf(url))) return url
        return replaceHost(url, lan)
    }

    fun host(playlist: SavedPlaylist?): String {
        val wan = playlist?.xtreamHost?.trim().orEmpty()
        val lan = lanHost(playlist)
        if (lan.isNullOrBlank() || !onWifi() || !reachable(lan, 80)) return wan
        return lan
    }

    private fun lanHost(playlist: SavedPlaylist?): String? {
        val id = playlist?.id ?: return null
        lanByPlaylist[id]?.let { return it }
        val stored = app?.getSharedPreferences("olympus_host_route", Context.MODE_PRIVATE)
            ?.getString(id, null)
            ?.trim()
            .orEmpty()
        if (stored.isNotBlank()) lanByPlaylist[id] = stored
        return stored.takeIf { it.isNotBlank() }
    }

    private fun rememberFromUrl(playlist: SavedPlaylist, url: String) {
        val host = hostOf(url) ?: return
        if (isPrivateHost(host)) remember(playlist, host)
        val configured = playlist.xtreamHost?.let { hostOf(it) ?: it.substringAfter("://").substringBefore("/") }
        if (!configured.isNullOrBlank() && isPrivateHost(configured)) remember(playlist, configured)
    }

    private fun onWifi(): Boolean {
        val context = app ?: return false
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = manager.activeNetwork ?: return false
        val caps = manager.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private fun reachable(host: String, port: Int): Boolean {
        val key = "$host:$port"
        val now = System.currentTimeMillis()
        lanReachable[key]?.let { (ok, at) ->
            if (now - at < 15_000L) return ok
        }
        val ok = runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port.coerceAtLeast(1)), 250)
            }
            true
        }.getOrDefault(false)
        lanReachable[key] = ok to now
        return ok
    }

    internal fun isPrivateHost(host: String): Boolean {
        val clean = host.substringBefore('%').trim().lowercase()
        if (clean == "localhost" || clean.endsWith(".local")) return true
        val parts = clean.split('.')
        if (parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }) {
            val a = parts[0].toInt()
            val b = parts[1].toInt()
            return a == 10 || a == 127 || (a == 192 && b == 168) || (a == 172 && b in 16..31) || (a == 169 && b == 254)
        }
        return false
    }

    internal fun replaceHost(url: String, host: String): String {
        val uri = runCatching { URI(url) }.getOrNull() ?: return url
        val current = uri.host ?: return url
        if (current.equals(host, ignoreCase = true)) return url
        return url.replaceFirst(current, host)
    }

    private fun hostOf(url: String): String? =
        runCatching { URI(url).host }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: url.substringAfter("://", "").substringBefore("/").substringBefore(":").takeIf { it.isNotBlank() }

    private fun portOf(url: String): Int {
        val uri = runCatching { URI(url) }.getOrNull()
        val port = uri?.port ?: -1
        if (port > 0) return port
        return if (url.startsWith("https://")) 443 else 80
    }
}
