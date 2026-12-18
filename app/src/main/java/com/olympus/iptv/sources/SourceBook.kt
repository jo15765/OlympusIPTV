package com.olympus.iptv.sources

import android.content.Context
import com.google.gson.Gson
import com.olympus.iptv.data.AppJson
import java.io.File

data class JellyfinLink(
    val name: String = "",
    val url: String = "",
    val username: String = "",
    val userId: String = "",
    val token: String = "",
    val deviceId: String = "",
    val kind: String = ""
)

data class PlexLink(
    val clientId: String = "",
    val token: String = "",
    val serverName: String = "",
    val serverUrl: String = ""
)

data class JellyseerrLink(
    val url: String = "",
    val apiKey: String = ""
)

data class MusicLink(
    val url: String = "",
    val username: String = "",
    val password: String = ""
)

data class SourceBook(
    val jellyfin: List<JellyfinLink>? = emptyList(),
    val plex: PlexLink? = null,
    val jellyseerr: JellyseerrLink? = null,
    val music: MusicLink? = null
) {
    fun servers(): List<JellyfinLink> = jellyfin.orEmpty().filter { it.token.isNotBlank() && it.url.isNotBlank() }

    fun serversFor(kind: String): List<JellyfinLink> = servers().filter { it.kind == kind || it.kind.isBlank() }
}

object SourcesStore {
    private val gson: Gson get() = AppJson.gson
    private val lock = Any()

    fun read(context: Context): SourceBook {
        val file = file(context)
        if (!file.exists()) return SourceBook()
        return synchronized(lock) {
            runCatching { gson.fromJson(file.readText(), SourceBook::class.java) }.getOrNull() ?: SourceBook()
        }
    }

    fun write(context: Context, book: SourceBook) {
        val file = file(context)
        synchronized(lock) {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(gson.toJson(book))
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText())
                tmp.delete()
            }
        }
    }

    private fun file(context: Context): File = File(context.applicationContext.filesDir, "sources.json")
}
