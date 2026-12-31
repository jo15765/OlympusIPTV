package com.olympus.iptv.playlist

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Dispatcharr's public HTTP API. Xtream login stays on the XC endpoints;
 * this client is only used after the host fingerprints as Dispatcharr.
 */
object DispatcharrClient {
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val uuidPath = Regex(
        """/proxy/ts/stream/([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})""",
        RegexOption.IGNORE_CASE
    )

    data class Tokens(val access: String, val refresh: String?)

    data class ChannelMap(
        val channelId: String,
        val uuid: String,
        val tvgId: String? = null
    )

    fun interface HttpCall {
        fun exchange(method: String, url: String, body: String?, bearer: String?): Reply
    }

    data class Reply(val code: Int, val body: String, val contentType: String?)

    @Volatile
    internal var http: HttpCall = OkHttpCall

    internal fun resetHttp() {
        http = OkHttpCall
    }

    fun normalizeHost(host: String): String =
        XtreamClient.normalizeHost(host).trimEnd('/')

    fun looksLikeDispatcharr(host: String): Boolean {
        val base = normalizeHost(host)
        if (base.isBlank()) return false
        val token = runCatching { http.exchange("GET", "$base/api/accounts/token/", null, null) }.getOrNull()
        if (token != null && token.code == 405 && token.body.contains("Method", ignoreCase = true)) {
            return true
        }
        val schema = runCatching { http.exchange("GET", "$base/api/schema/", null, null) }.getOrNull()
        if (schema != null && schema.code in 200..299 && schema.body.contains("Dispatcharr API")) {
            return true
        }
        val proxy = runCatching {
            http.exchange("GET", "$base/proxy/ts/stream/00000000-0000-0000-0000-000000000000", null, null)
        }.getOrNull()
        return proxy != null && proxy.body.contains("No Stream matches", ignoreCase = true)
    }

    fun login(host: String, username: String, password: String): Tokens? {
        if (username.isBlank() || password.isBlank()) return null
        val base = normalizeHost(host)
        val payload = JsonObject().apply {
            addProperty("username", username)
            addProperty("password", password)
        }.toString()
        val reply = runCatching {
            http.exchange("POST", "$base/api/accounts/token/", payload, null)
        }.getOrNull() ?: return null
        if (reply.code !in 200..299) return null
        val root = parseObject(reply.body) ?: return null
        val access = root.string("access") ?: return null
        return Tokens(access, root.string("refresh"))
    }

    fun listChannels(host: String, access: String): List<ChannelMap> {
        val base = normalizeHost(host)
        val out = ArrayList<ChannelMap>()
        var page = 1
        var next: String? = "$base/api/channels/channels/?page_size=500&page=1"
        while (page <= 40) {
            val pageUrl = next?.takeIf { it.isNotBlank() } ?: break
            val reply = runCatching { http.exchange("GET", pageUrl, null, access) }.getOrNull() ?: break
            if (reply.code !in 200..299) break
            val root = runCatching { JsonParser.parseString(reply.body) }.getOrNull() ?: break
            val rows = rowsOf(root)
            rows.forEach { row ->
                val id = row.string("id") ?: row.intString("id") ?: return@forEach
                val uuid = row.string("uuid") ?: return@forEach
                if (uuid.isNotBlank()) out += ChannelMap(id, uuid, row.string("tvg_id"))
            }
            next = nextPage(root, base, page)
            page += 1
            if (rows.isEmpty()) break
        }
        return out
    }

    fun nextStream(host: String, access: String, channelKey: String): Boolean {
        if (channelKey.isBlank() || access.isBlank()) return false
        val base = normalizeHost(host)
        val reply = runCatching {
            http.exchange("POST", "$base/proxy/ts/next_stream/$channelKey", "{}", access)
        }.getOrNull() ?: return false
        return reply.code in 200..299
    }

    fun fetchGrid(host: String, access: String, channelIds: List<String> = emptyList()): String? {
        if (access.isBlank()) return null
        val base = normalizeHost(host)
        val chunks = if (channelIds.isEmpty()) listOf(emptyList()) else channelIds.distinct().chunked(200)
        val programs = StringBuilder()
        var any = false
        for (chunk in chunks) {
            val query = if (chunk.isEmpty()) {
                ""
            } else {
                "?channel_ids=" + chunk.joinToString(",") { id ->
                    java.net.URLEncoder.encode(id, Charsets.UTF_8.name())
                }
            }
            val reply = runCatching {
                http.exchange("GET", "$base/api/epg/grid/$query", null, access)
            }.getOrNull() ?: return if (any) wrapGrid(programs) else null
            if (reply.code !in 200..299) return if (any) wrapGrid(programs) else null
            val rows = gridRows(reply.body) ?: continue
            if (rows.isNotEmpty()) {
                if (any) programs.append(',')
                programs.append(rows)
                any = true
            }
        }
        return if (any) wrapGrid(programs) else null
    }

    fun proxyUrl(host: String, uuid: String): String {
        val base = "${normalizeHost(host)}/proxy/ts/stream/$uuid"
        if (!com.olympus.iptv.BuildConfig.IS_MOBILE_BUILD) return base
        return "$base?behind_seconds=${com.olympus.iptv.ui.player.PlayerBuffers.MOBILE_BEHIND_SECONDS}"
    }

    fun uuidFromUrl(url: String): String? =
        uuidPath.find(url.substringBefore('?').substringBefore('#'))?.groupValues?.getOrNull(1)

    fun isProxyUrl(url: String): Boolean = uuidFromUrl(url) != null

    private fun nextPage(root: JsonElement, base: String, page: Int): String? {
        if (!root.isJsonObject) return null
        val next = root.asJsonObject.string("next") ?: return null
        if (next.startsWith("http://") || next.startsWith("https://")) return next
        if (next.startsWith("/")) return base + next
        return "$base/api/channels/channels/?page_size=500&page=${page + 1}"
    }

    private fun rowsOf(root: JsonElement): List<JsonObject> {
        val array: JsonArray = when {
            root.isJsonArray -> root.asJsonArray
            root.isJsonObject && root.asJsonObject.get("results")?.isJsonArray == true ->
                root.asJsonObject.getAsJsonArray("results")
            else -> return emptyList()
        }
        return array.mapNotNull { item -> item.takeIf { it.isJsonObject }?.asJsonObject }
    }

    private fun wrapGrid(rows: StringBuilder): String = "{\"data\":[$rows]}"

    private fun gridRows(body: String): String? {
        val root = runCatching { JsonParser.parseString(body) }.getOrNull() ?: return null
        val array = when {
            root.isJsonArray -> root.asJsonArray
            root.isJsonObject && root.asJsonObject.get("data")?.isJsonArray == true ->
                root.asJsonObject.getAsJsonArray("data")
            else -> return null
        }
        if (array.size() == 0) return ""
        return array.joinToString(",") { it.toString() }
    }

    private fun parseObject(body: String): JsonObject? =
        runCatching { JsonParser.parseString(body) }.getOrNull()?.takeIf { it.isJsonObject }?.asJsonObject

    private fun JsonObject.string(key: String): String? {
        val value = get(key) ?: return null
        if (!value.isJsonPrimitive) return null
        return value.asString.trim().takeIf { it.isNotEmpty() && it != "null" }
    }

    private fun JsonObject.intString(key: String): String? {
        val value = get(key) ?: return null
        if (!value.isJsonPrimitive || !value.asJsonPrimitive.isNumber) return null
        return value.asInt.toString()
    }

    private object OkHttpCall : HttpCall {
        private val client: OkHttpClient by lazy {
            HttpClients.xtream.newBuilder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .callTimeout(25, TimeUnit.SECONDS)
                .build()
        }

        override fun exchange(method: String, url: String, body: String?, bearer: String?): Reply {
            val builder = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("User-Agent", "Olympus-IPTV")
            if (!bearer.isNullOrBlank()) {
                builder.header("Authorization", "Bearer $bearer")
            }
            when (method) {
                "POST" -> builder.post((body ?: "{}").toRequestBody(jsonType))
                else -> builder.get()
            }
            client.newCall(builder.build()).execute().use { response ->
                val text = response.body.string().orEmpty()
                return Reply(response.code, text, response.header("Content-Type"))
            }
        }
    }
}
