package com.olympus.iptv.vpn

import android.content.Context
import com.olympus.iptv.OlympusIptvApp
import com.olympus.iptv.playlist.HostRoute
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

internal object StreamRoutes {
    private val ipv4 = ConcurrentHashMap.newKeySet<String>()

    fun snapshot(): List<String> = ipv4.sorted()

    fun seed(context: Context) {
        if (!AppTunnel.usesStreamTunnel()) return
        val app = context.applicationContext as? OlympusIptvApp ?: return
        val playlist = runCatching { runBlocking { app.playlistStore.session.first() } }.getOrNull()
        val host = HostRoute.host(playlist).ifBlank { playlist?.xtreamHost.orEmpty() }
        includeHost(host)
        playlist?.xtreamHost?.let { includeHost(it) }
    }

    fun includeUrl(url: String): Boolean {
        val host = runCatching { URI(url).host }.getOrNull().orEmpty()
        return includeHost(host)
    }

    fun includeHost(raw: String): Boolean {
        val host = raw.substringAfter("://").substringBefore("/").substringBefore(":").trim()
        if (host.isBlank()) return false
        val literal = LanRoutes.parse(host)
        if (literal != null) return addIp(host)
        val resolved = runCatching { InetAddress.getAllByName(host) }.getOrNull() ?: return false
        return includeAddresses(resolved.toList())
    }

    fun includeAddresses(addresses: List<InetAddress>): Boolean {
        var added = false
        for (address in addresses) {
            val ip = (address as? Inet4Address)?.hostAddress ?: continue
            if (addIp(ip)) added = true
        }
        return added
    }

    private fun addIp(ip: String): Boolean {
        if (LanRoutes.parse(ip) == null) return false
        if (LanRoutes.isPrivateV4(ip)) return false
        return ipv4.add(ip)
    }
}
