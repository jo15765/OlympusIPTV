package com.olympus.iptv.vpn

import android.content.Context
import com.google.gson.JsonObject
import com.olympus.iptv.AppLog
import com.olympus.iptv.BuildConfig
import com.olympus.iptv.OlympusIptvApp
import com.olympus.iptv.playlist.LineupClient
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

internal object StreamTunnelEnroll {
    @Volatile private var nextTryAt = 0L
    private val lock = Any()

    fun ensure(context: Context): Boolean {
        if (!BuildConfig.IS_MOBILE_BUILD) return false
        val app = context.applicationContext as? OlympusIptvApp ?: return false
        synchronized(lock) {
            val saved = VpnStore.load(context)
            if (saved?.toConfig() != null && saved.provider != "olympus" && saved.connected != false) {
                return true
            }
            if (saved?.toConfig() != null && saved.provider == "olympus" && saved.connected != false) {
                return true
            }
            if (System.currentTimeMillis() < nextTryAt) return false
            val ok = runCatching { enroll(app) }.getOrDefault(false)
            if (!ok) nextTryAt = System.currentTimeMillis() + 60_000L
            return ok
        }
    }

    private fun enroll(app: OlympusIptvApp): Boolean {
        val session = runBlocking { app.playlistStore.session.first() } ?: return false
        val email = session.email?.trim().orEmpty()
        if (email.isBlank() || !email.contains("@")) return false
        val deviceId = runBlocking { app.playlistStore.deviceId() }
        if (deviceId.isBlank()) return false
        val existing = VpnStore.load(app)
        val privateKey = existing?.privateKey?.takeIf { existing.provider == "olympus" && it.isNotBlank() }
            ?: WgKeys.text(WgKeys.generate().first)
        val publicKey = WgKeys.text(WgKeys.publicOf(WgKeys.raw(privateKey)))
        val reply = LineupClient(app).enrollStreamTunnel(email, deviceId, publicKey) ?: return false
        val address = reply.get("address")?.asString?.substringBefore("/")?.trim().orEmpty()
        val peer = reply.get("serverPublicKey")?.asString?.trim().orEmpty()
        val host = reply.get("endpointHost")?.asString?.trim().orEmpty()
        val port = reply.get("endpointPort")?.asInt ?: 51820
        if (address.isBlank() || peer.isBlank() || host.isBlank()) return false
        val dns = reply.getAsJsonArray("dns")?.mapNotNull { item ->
            item.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotBlank() }
        }.orEmpty().ifEmpty { listOf("1.1.1.1") }
        val next = SavedVpn().apply {
            provider = "olympus"
            label = reply.get("label")?.asString?.ifBlank { host } ?: host
            this.privateKey = privateKey
            this.address = address
            this.dns = dns
            peerKey = peer
            endpointHost = host
            endpointPort = port
            connected = true
        }
        VpnStore.save(app, next)
        AppLog.info("VPN", "Mobile stream tunnel enrolled")
        return true
    }
}
