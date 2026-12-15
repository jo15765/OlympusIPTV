package com.olympus.iptv.playlist

import android.content.Context
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.olympus.iptv.data.Channel
import org.json.JSONObject
import java.io.File

object StreamHeaders {
    data class Pair(val userAgent: String?, val referer: String?)

    private const val FILE = "stream-headers.json"
    private val memory = HashMap<String, Pair>()
    @Volatile private var fileLoaded = false
    private val defaultFactory by lazy {
        OkHttpDataSource.Factory(HttpClients.stream).setUserAgent("Olympus-IPTV")
    }
    private val customFactories = HashMap<Pair, OkHttpDataSource.Factory>()

    fun warm(context: Context) {
        if (fileLoaded) return
        val app = context.applicationContext
        val loaded = runCatching {
            val file = File(app.filesDir, FILE)
            if (!file.exists()) return@runCatching emptyMap<String, Pair>()
            val root = JSONObject(file.readText())
            val out = HashMap<String, Pair>()
            val playlists = root.keys()
            while (playlists.hasNext()) {
                val playlistId = playlists.next()
                val bucket = root.optJSONObject(playlistId) ?: continue
                val channels = bucket.keys()
                while (channels.hasNext()) {
                    val channelId = channels.next()
                    val row = bucket.optJSONObject(channelId) ?: continue
                    val ua = row.optString("ua").ifBlank { null }
                    val ref = row.optString("ref").ifBlank { null }
                    if (ua != null || ref != null) {
                        out[key(playlistId, channelId)] = Pair(ua, ref)
                    }
                }
            }
            out
        }.getOrDefault(emptyMap())
        synchronized(memory) {
            if (!fileLoaded) {
                for ((k, v) in loaded) memory.putIfAbsent(k, v)
                fileLoaded = true
            }
        }
    }

    fun remember(context: Context, playlistId: String, channels: List<Channel>) {
        val useful = channels.filter { !it.userAgent.isNullOrBlank() || !it.httpReferer.isNullOrBlank() }
        if (useful.isEmpty()) return
        synchronized(memory) {
            useful.forEach { channel ->
                memory[key(playlistId, channel.id)] = Pair(channel.userAgent, channel.httpReferer)
            }
        }
        runCatching {
            val file = File(context.applicationContext.filesDir, FILE)
            val root = if (file.exists()) JSONObject(file.readText()) else JSONObject()
            val bucket = root.optJSONObject(playlistId) ?: JSONObject()
            useful.forEach { channel ->
                val row = JSONObject()
                channel.userAgent?.let { row.put("ua", it) }
                channel.httpReferer?.let { row.put("ref", it) }
                bucket.put(channel.id, row)
            }
            root.put(playlistId, bucket)
            file.writeText(root.toString())
        }.let { }
    }

    fun lookup(context: Context, playlistId: String?, channel: Channel?): Pair {
        if (channel == null) return Pair(null, null)
        if (!channel.userAgent.isNullOrBlank() || !channel.httpReferer.isNullOrBlank()) {
            return Pair(channel.userAgent, channel.httpReferer)
        }
        if (playlistId.isNullOrBlank()) return Pair(null, null)
        val cached = synchronized(memory) {
            val hit = memory[key(playlistId, channel.id)]
            if (hit != null) return hit
            if (fileLoaded) return Pair(null, null)
            null
        }
        if (cached != null) return cached
        warm(context)
        return synchronized(memory) { memory[key(playlistId, channel.id)] ?: Pair(null, null) }
    }

    fun httpFactory(
        context: Context,
        playlistId: () -> String?,
        channel: () -> Channel?
    ): DataSource.Factory {
        return DataSource.Factory {
            val pair = lookup(context, playlistId(), channel())
            val ua = pair.userAgent?.ifBlank { null }
            val referer = pair.referer?.ifBlank { null }
            if (ua == null && referer == null) {
                return@Factory defaultFactory.createDataSource()
            }
            val normalized = Pair(ua, referer)
            val factory = synchronized(customFactories) {
                customFactories.getOrPut(normalized) {
                    OkHttpDataSource.Factory(HttpClients.stream)
                        .setUserAgent(ua ?: "Olympus-IPTV")
                        .apply {
                            if (referer != null) {
                                setDefaultRequestProperties(mapOf("Referer" to referer))
                            }
                        }
                }
            }
            factory.createDataSource()
        }
    }

    private fun key(playlistId: String, channelId: String) = "$playlistId\n$channelId"
}
