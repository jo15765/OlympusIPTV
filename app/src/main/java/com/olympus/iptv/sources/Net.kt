package com.olympus.iptv.sources

import com.olympus.iptv.playlist.HttpClients
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

internal object Net {
    private val json = "application/json; charset=utf-8".toMediaType()
    private val client = HttpClients.shared.newBuilder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(16, TimeUnit.SECONDS)
        .build()

    fun get(url: String, headers: Map<String, String> = emptyMap()): String = call("GET", url, null, headers)

    fun post(url: String, body: String, headers: Map<String, String> = emptyMap()): String =
        call("POST", url, body, headers)

    private fun call(method: String, url: String, body: String?, headers: Map<String, String>): String {
        val builder = Request.Builder().url(url)
        headers.forEach { (name, value) -> builder.header(name, value) }
        when (method) {
            "POST" -> builder.post((body ?: "").toRequestBody(json))
            else -> builder.get()
        }
        client.newCall(builder.build()).execute().use { response ->
            val text = response.body.string().orEmpty()
            if (!response.isSuccessful) {
                throw SourceException(message(text, response.code))
            }
            return text
        }
    }

    private fun message(text: String, code: Int): String {
        val parsed = runCatching { com.google.gson.JsonParser.parseString(text).asJsonObject }.getOrNull()
        val fromServer = parsed?.get("message")?.takeIf { !it.isJsonNull }?.asString
            ?: parsed?.get("error")?.takeIf { !it.isJsonNull }?.asString
        if (!fromServer.isNullOrBlank()) return fromServer
        if (code == 401 || code == 403) return "That sign-in was rejected"
        return "The server did not answer ($code)"
    }
}

class SourceException(message: String) : Exception(message)

fun sourceUrl(raw: String): String {
    var url = raw.trim()
    if (url.isEmpty()) return ""
    if (!url.contains("://")) url = "http://$url"
    return url.trimEnd('/')
}
