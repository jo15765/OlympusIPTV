package com.olympus.iptv.playlist

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.olympus.iptv.BuildConfig
import com.olympus.iptv.data.Category
import com.olympus.iptv.data.EpgProgram
import com.olympus.iptv.data.Channel
import com.olympus.iptv.data.ContentKind
import com.olympus.iptv.data.LineupConfig
import com.olympus.iptv.data.RecordingBook
import com.olympus.iptv.data.WatchEntry
import com.olympus.iptv.portal.DashboardHost
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody

class LineupClient(
    private val context: Context,
    private val http: OkHttpClient = defaultHttp
) {
    private val gson: Gson get() = sharedGson
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val prefs by lazy {
        context.applicationContext.getSharedPreferences("olympus_cloud_auth", Context.MODE_PRIVATE)
    }

    private fun baseUrl(): String {
        val cloud = BuildConfig.PORTAL_CLOUD_URL.trim().trimEnd('/')
        if (cloud.startsWith("http://") || cloud.startsWith("https://")) return cloud
        return DashboardHost.ensureReachable().trimEnd('/')
    }

    fun dashboardAddress(): String = DashboardHost.url()

    fun enrollStreamTunnel(email: String, deviceId: String, publicKey: String): JsonObject? {
        if (!cloudKeyReady()) return null
        val token = ensureDeviceToken(email, deviceId) ?: return null
        val payload = JsonObject().apply {
            addProperty("email", email)
            addProperty("deviceId", deviceId)
            addProperty("publicKey", publicKey)
        }
        return runCatching {
            postJsonRaw("${baseUrl()}/api/stream-tunnel/enroll", payload, token, deviceId)
        }.recoverCatching { error ->
            val rejected = error.message.orEmpty().contains("HTTP 401")
            if (!rejected) throw error
            val fresh = ensureDeviceToken(email, deviceId, replaceRejected = true) ?: throw error
            postJsonRaw("${baseUrl()}/api/stream-tunnel/enroll", payload, fresh, deviceId)
        }.onFailure { error ->
            com.olympus.iptv.AppLog.info(
                "VPN",
                "Stream tunnel enroll did not finish: ${error.message ?: error.javaClass.simpleName}"
            )
        }.getOrNull()
    }

    private fun tokenKey(email: String, deviceId: String): String =
        "tok_${email.trim().lowercase()}_${deviceId.trim()}"

    private fun cloudKeyReady(): Boolean {
        if (BuildConfig.PORTAL_API_KEY.trim().isNotEmpty()) return true
        if (missingCloudKeyLogged.compareAndSet(false, true)) {
            com.olympus.iptv.AppLog.info("Catalog", "Cloud API key is missing from this build")
        }
        return false
    }

    fun ensureDeviceToken(email: String, deviceId: String, replaceRejected: Boolean = false): String? {
        if (!cloudKeyReady()) return null
        val key = tokenKey(email, deviceId)
        synchronized(tokenLock) {
            if (!replaceRejected) {
                prefs.getString(key, null)?.takeIf { it.isNotBlank() }?.let { return it }
                val failedAt = registerFailedAt[key] ?: 0L
                if (failedAt > 0L && System.currentTimeMillis() - failedAt < REGISTER_RETRY_MS) return null
            } else {
                prefs.edit().remove(key).apply()
            }
            val issued = registerDeviceToken(email, deviceId, reissue = replaceRejected)
                ?: if (!replaceRejected) registerDeviceToken(email, deviceId, reissue = true) else null
            if (!issued.isNullOrBlank()) {
                registerFailedAt.remove(key)
                prefs.edit().putString(key, issued).apply()
                cloudPausedUntil = 0L
                return issued
            }
            registerFailedAt[key] = System.currentTimeMillis()
            if (replaceRejected) {
                com.olympus.iptv.AppLog.info("Catalog", "Saved device credential was rejected and a replacement was not issued")
                pauseCloudAuth()
                return null
            }
            com.olympus.iptv.AppLog.info("Catalog", "Cloud register did not issue a device credential")
            return null
        }
    }

    private fun registerDeviceToken(email: String, deviceId: String, reissue: Boolean): String? {
        val payload = JsonObject().apply {
            addProperty("email", email)
            addProperty("deviceId", deviceId)
            addProperty("platform", "android")
            if (reissue) addProperty("reissue", true)
        }
        val registered = runCatching { postJsonRaw("${baseUrl()}/api/register", payload, null, deviceId) }
        registered.exceptionOrNull()?.let { error ->
            com.olympus.iptv.AppLog.info(
                "Catalog",
                "Device register failed: ${error.message ?: error.javaClass.simpleName}"
            )
        }
        return registered.getOrNull()?.get("deviceToken")?.takeIf { !it.isJsonNull }?.asString
    }

    fun subscribeSyncEvents(
        scope: CoroutineScope,
        email: String,
        deviceId: String,
        onSyncEvent: suspend (table: String) -> Unit
    ): Job = scope.launch(Dispatchers.IO) {
        var backoffMs = 2_000L
        while (isActive) {
            val token = ensureDeviceToken(email, deviceId)
            val url = "${baseUrl()}/api/events?email=${enc(email)}&deviceId=${enc(deviceId)}"
            val reqBuilder = Request.Builder()
                .url(url)
                .get()
                .header("Accept", "text/event-stream")
                .header("Cache-Control", "no-cache")
                .header("X-Device-Id", deviceId)
            if (!token.isNullOrBlank()) reqBuilder.header("X-Device-Token", token)
            try {
                sseHttp.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("SSE HTTP ${resp.code}")
                    backoffMs = 2_000L
                    val body = resp.body
                    BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8)).use { reader ->
                        var currentEvent = ""
                        while (isActive) {
                            val line = reader.readLine() ?: break
                            if (line.startsWith("event:")) {
                                currentEvent = line.removePrefix("event:").trim()
                            } else if (line.startsWith("data:") && currentEvent == "sync") {
                                val rawJson = line.removePrefix("data:").trim()
                                val table = runCatching {
                                    JsonParser.parseString(rawJson).asJsonObject.get("table")?.asString.orEmpty()
                                }.getOrDefault("lineup_configs")
                                runCatching { onSyncEvent(table) }.let { }
                                currentEvent = ""
                            } else if (line.isEmpty()) {
                                currentEvent = ""
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                if (!isActive) break
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
            }
        }
    }

    fun pushProviderLogin(
        playlist: com.olympus.iptv.data.SavedPlaylist,
        deviceId: String,
        fallbackEmail: String = ""
    ): Boolean {
        val cloud = BuildConfig.PORTAL_CLOUD_URL.trim()
        if (!cloud.startsWith("http://") && !cloud.startsWith("https://")) return false
        val email = playlist.email?.trim()?.takeIf { it.contains("@") } ?: fallbackEmail.trim()
        val zip = playlist.homeZip?.filter { it.isDigit() }?.take(5).orEmpty().ifBlank { "10001" }
        if (!email.contains("@") || deviceId.isBlank()) return false
        val isM3u = playlist.type == com.olympus.iptv.data.PlaylistType.M3U
        val rawHost = playlist.xtreamHost?.trim().orEmpty()
        val host = when {
            rawHost.isBlank() -> ""
            rawHost.startsWith("http://", ignoreCase = true) || rawHost.startsWith("https://", ignoreCase = true) -> rawHost
            else -> "http://$rawHost"
        }
        val url = playlist.m3uUrl?.trim().orEmpty()
        val user = (if (isM3u) playlist.username else playlist.xtreamUsername)?.trim().orEmpty()
        val pass = (if (isM3u) playlist.password else playlist.xtreamPassword).orEmpty()
        if (isM3u && !url.startsWith("http", ignoreCase = true)) return false
        if (!isM3u && (!host.startsWith("http", ignoreCase = true) || user.isBlank() || pass.isBlank())) return false
        val body = JsonObject().apply {
            addProperty("email", email)
            addProperty("deviceId", deviceId)
            addProperty("zip", zip)
            addProperty("mode", if (isM3u) "m3u" else "xtream")
            addProperty("host", host)
            addProperty("url", url)
            addProperty("username", user)
            addProperty("password", pass)
            addProperty("includeVod", playlist.includeVod)
            addProperty("includeInternational", playlist.includeInternational == true)
        }
        return runCatching {
            postJson("${baseUrl()}/api/setup", body, null, deviceId)?.get("ok")?.asBoolean == true
        }.onFailure { err ->
            com.olympus.iptv.AppLog.error("Cloud", "Failed to register provider login: ${err.message ?: err.javaClass.simpleName}", err)
        }.getOrDefault(false)
    }

    fun pullProviderLogin(deviceId: String): JsonObject? {
        val cloud = BuildConfig.PORTAL_CLOUD_URL.trim()
        if (!cloud.startsWith("http://") && !cloud.startsWith("https://")) return null
        if (deviceId.isBlank()) return null
        val url = "${baseUrl()}/api/provider-login?deviceId=${enc(deviceId)}"
        return runCatching {
            http.newCall(
                Request.Builder().url(url).get().header("X-Device-Id", deviceId).build()
            ).execute().use { resp ->
                if (resp.code == 404) return null
                if (!resp.isSuccessful) return null
                JsonParser.parseString(resp.body.string().orEmpty()).asJsonObject
            }
        }.getOrNull()
    }

    fun pullSyncStamp(deviceId: String): JsonObject? {
        val cloud = BuildConfig.PORTAL_CLOUD_URL.trim()
        if (!cloud.startsWith("http://") && !cloud.startsWith("https://")) return null
        if (deviceId.isBlank()) return null
        val url = "${baseUrl()}/api/sync/stamp?deviceId=${enc(deviceId)}"
        return runCatching {
            http.newCall(
                Request.Builder().url(url).get().header("X-Device-Id", deviceId).build()
            ).execute().use { resp ->
                if (!resp.isSuccessful) return null
                JsonParser.parseString(resp.body.string().orEmpty()).asJsonObject
            }
        }.getOrNull()
    }

    fun pullFavorites(email: String, deviceId: String): Pair<List<String>, Long>? {
        val token = ensureDeviceToken(email, deviceId)
        val url = "${baseUrl()}/api/favorites?email=${enc(email)}&deviceId=${enc(deviceId)}"
        val body = runCatching { getJson(url, token, deviceId) }.getOrNull() ?: return null
        val rev = body.get("revision")?.asLong ?: return null
        val arr = body.getAsJsonArray("ids") ?: return emptyList<String>() to rev
        val out = ArrayList<String>(arr.size())
        arr.forEach { out.add(it.asString) }
        return out to rev
    }

    fun pullRecordings(email: String, deviceId: String): RecordingBook? {
        val token = ensureDeviceToken(email, deviceId)
        val url = "${baseUrl()}/api/recordings?email=${enc(email)}&deviceId=${enc(deviceId)}"
        return runCatching {
            getJson(url, token, deviceId)?.getAsJsonObject("recordings")?.let {
                gson.fromJson(it, RecordingBook::class.java)
            }
        }.getOrNull()
    }

    fun remoteLineup(email: String, deviceId: String): LineupConfig? {
        val token = ensureDeviceToken(email, deviceId)
        val url = "${baseUrl()}/api/lineup?email=${enc(email)}&deviceId=${enc(deviceId)}"
        return getJson(url, token, deviceId)?.getAsJsonObject("lineup")?.let {
            gson.fromJson(it, LineupConfig::class.java)
        }
    }

    fun push(email: String, deviceId: String, local: LineupConfig, baseRevision: Long = 0L): LineupConfig {
        val token = ensureDeviceToken(email, deviceId)
        val payload = JsonObject().apply {
            addProperty("email", email)
            addProperty("deviceId", deviceId)
            add("lineup", gson.toJsonTree(local))
            if (baseRevision > 0L) addProperty("baseRevision", baseRevision)
        }
        val pushed = postJson("${baseUrl()}/api/lineup", payload, token, deviceId)?.getAsJsonObject("lineup")?.let {
            gson.fromJson(it, LineupConfig::class.java)
        }
        return pushed ?: local
    }

    fun reconcile(email: String, deviceId: String, local: LineupConfig): LineupConfig {
        val token = ensureDeviceToken(email, deviceId)
        val url = "${baseUrl()}/api/lineup?email=${enc(email)}&deviceId=${enc(deviceId)}"
        val remote = getJson(url, token, deviceId)?.getAsJsonObject("lineup")?.let {
            gson.fromJson(it, LineupConfig::class.java)
        }
        val localRev = local.revision ?: 0L
        val remoteRev = remote?.revision ?: 0L
        if (remote != null && remoteRev > localRev) {
            return AdultGroup.preserveLocalParentalOverrides(local, remote)
        }
        val payload = JsonObject().apply {
            addProperty("email", email)
            addProperty("deviceId", deviceId)
            add("lineup", gson.toJsonTree(local))
        }
        val pushed = postJson("${baseUrl()}/api/lineup", payload, token, deviceId)?.getAsJsonObject("lineup")?.let {
            gson.fromJson(it, LineupConfig::class.java)
        }
        return pushed ?: local
    }

    data class AccountDevice(
        val id: String,
        val name: String,
        val online: Boolean
    )

    fun fetchAccountDevices(email: String, deviceId: String): List<AccountDevice> {
        val token = ensureDeviceToken(email, deviceId)
        val url = "${baseUrl()}/api/devices?email=${enc(email)}"
        val arr = getJson(url, token, deviceId)?.getAsJsonArray("devices") ?: return emptyList()
        val out = ArrayList<AccountDevice>(arr.size())
        for (el in arr) {
            val obj = el.asJsonObject
            val id = obj.get("id")?.takeUnless { it.isJsonNull }?.asString?.trim().orEmpty()
            if (id.isEmpty()) continue
            val name = obj.get("name")?.takeUnless { it.isJsonNull }?.asString?.trim().orEmpty().ifEmpty { id }
            val online = obj.get("online")?.takeUnless { it.isJsonNull }?.asBoolean ?: false
            out.add(AccountDevice(id = id, name = name, online = online))
        }
        return out
    }

    fun cloneConfigToDevices(
        email: String,
        sourceDeviceId: String,
        targetDeviceIds: List<String>,
        lineup: LineupConfig
    ): List<String> {
        val targets = targetDeviceIds.map { it.trim() }.filter { it.isNotEmpty() && !it.equals(sourceDeviceId, ignoreCase = true) }.distinct()
        if (targets.isEmpty()) return emptyList()
        val token = ensureDeviceToken(email, sourceDeviceId)
        val payload = JsonObject().apply {
            addProperty("email", email)
            addProperty("sourceDeviceId", sourceDeviceId)
            add("targetDeviceIds", gson.toJsonTree(targets))
            add("lineup", gson.toJsonTree(lineup))
        }
        val resp = postJson("${baseUrl()}/api/devices/clone", payload, token, sourceDeviceId) ?: return emptyList()
        val copied = resp.getAsJsonArray("copiedTo") ?: return emptyList()
        return copied.mapNotNull { it.takeUnless { el -> el.isJsonNull }?.asString?.trim()?.takeIf { s -> s.isNotEmpty() } }
    }

    fun pushFavorites(
        email: String,
        deviceId: String,
        ids: List<String>,
        revision: Long,
        baseRevision: Long
    ) {
        val token = ensureDeviceToken(email, deviceId)
        val payload = JsonObject().apply {
            addProperty("email", email)
            addProperty("deviceId", deviceId)
            add("ids", gson.toJsonTree(ids))
            addProperty("revision", revision)
            addProperty("baseRevision", baseRevision)
        }
        runCatching { postJson("${baseUrl()}/api/favorites", payload, token, deviceId) }.let { }
    }

    fun syncFavorites(
        email: String,
        deviceId: String,
        localIds: List<String>,
        localRevision: Long
    ): Pair<List<String>, Long>? {
        val token = ensureDeviceToken(email, deviceId)
        val payload = JsonObject().apply {
            addProperty("email", email)
            addProperty("deviceId", deviceId)
            add("ids", gson.toJsonTree(localIds))
            addProperty("baseRevision", localRevision)
        }
        val fav = postJson("${baseUrl()}/api/favorites", payload, token, deviceId)?.getAsJsonObject("favorites") ?: return null
        val rev = fav.get("revision")?.asLong ?: localRevision
        val arr = fav.getAsJsonArray("ids") ?: return null
        val out = ArrayList<String>(arr.size())
        arr.forEach { out.add(it.asString) }
        return out to rev
    }

    fun pushWatchProgress(email: String, deviceId: String, entry: WatchEntry) {
        val token = ensureDeviceToken(email, deviceId)
        val payload = JsonObject().apply {
            addProperty("email", email)
            addProperty("deviceId", deviceId)
            addProperty("channelId", entry.channelId)
            entry.seriesId?.let { addProperty("seriesId", it) }
            entry.season?.let { addProperty("season", it) }
            addProperty("name", entry.name)
            addProperty("section", entry.section)
            addProperty("positionMs", entry.positionMs)
            addProperty("durationMs", entry.durationMs)
        }
        runCatching { postJson("${baseUrl()}/api/watch-history", payload, token, deviceId) }.let { }
    }

    fun fetchWatchHistory(email: String, deviceId: String): List<WatchEntry> {
        val token = ensureDeviceToken(email, deviceId)
        val url = "${baseUrl()}/api/watch-history?email=${enc(email)}&deviceId=${enc(deviceId)}&limit=40"
        val arr = getJson(url, token, deviceId)?.getAsJsonArray("items") ?: return emptyList()
        val out = ArrayList<WatchEntry>(arr.size())
        for (el in arr) {
            runCatching { out.add(gson.fromJson(el, WatchEntry::class.java)) }.let { }
        }
        return out
    }

    fun uploadRecording(email: String, deviceId: String, recordingId: String, file: File): Boolean {
        if (!file.isFile) return false
        val token = ensureDeviceToken(email, deviceId)
        val url = "${baseUrl()}/api/recordings/file?email=${enc(email)}&deviceId=${enc(deviceId)}&id=${enc(recordingId)}"
        val builder = Request.Builder()
            .url(url)
            .header("X-Device-Id", deviceId)
            .put(file.asRequestBody("video/mp2t".toMediaType()))
        if (!token.isNullOrBlank()) builder.header("X-Device-Token", token)
        return runCatching {
            http.newCall(builder.build()).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    fun pushRecordings(email: String, deviceId: String, book: RecordingBook): RecordingBook =
        syncRecordings(email, deviceId, book)

    fun syncRecordings(email: String, deviceId: String, local: RecordingBook): RecordingBook {
        val token = ensureDeviceToken(email, deviceId)
        val getUrl = "${baseUrl()}/api/recordings?email=${enc(email)}&deviceId=${enc(deviceId)}"
        val remote = runCatching {
            getJson(getUrl, token, deviceId)?.getAsJsonObject("recordings")?.let {
                gson.fromJson(it, RecordingBook::class.java)
            }
        }.getOrNull()
        val localRev = local.revision ?: 0L
        val remoteRev = remote?.revision ?: 0L
        if (remote != null && remoteRev > localRev) return remote
        val payload = JsonObject().apply {
            addProperty("email", email)
            addProperty("deviceId", deviceId)
            add("recordings", gson.toJsonTree(local))
        }
        return runCatching {
            postJson("${baseUrl()}/api/recordings", payload, token, deviceId)?.getAsJsonObject("recordings")?.let {
                gson.fromJson(it, RecordingBook::class.java)
            }
        }.getOrNull() ?: local
    }

    data class RemoteReminder(
        val id: String = "",
        val channelId: String = "",
        val channelNumber: Int = 0,
        val channelName: String = "",
        val title: String = "",
        val startMillis: Long = 0L,
        val leadMinutes: Int = 15
    )

    data class CloudCatalogResponse(
        val categories: List<com.olympus.iptv.data.Category> = emptyList(),
        val channels: List<com.olympus.iptv.data.Channel> = emptyList(),
        val stamp: Long = 0L,
        val unchanged: Boolean = false,
        val delta: Boolean = false,
        val etag: String? = null
    )

    fun fetchCloudCatalog(
        email: String,
        deviceId: String,
        kind: String,
        sinceMs: Long = 0L,
        etag: String? = null,
        allowReissue: Boolean = true
    ): CloudCatalogResponse? {
        if (!cloudKeyReady()) return null
        val token = ensureDeviceToken(email, deviceId)
        val catalogPath = if (BuildConfig.IS_MOBILE_BUILD) "/api/mobile/catalog" else "/api/catalog/sync"
        val url = buildString {
            append(baseUrl())
            append(catalogPath)
            append("?email=")
            append(enc(email))
            append("&deviceId=")
            append(enc(deviceId))
            append("&kind=")
            append(kind)
            if (sinceMs > 0L) {
                append("&since=")
                append(sinceMs)
            }
        }
        val builder = Request.Builder()
            .url(url)
            .header("X-Device-Id", deviceId)
            .header("Cache-Control", "no-cache")
            .cacheControl(okhttp3.CacheControl.FORCE_NETWORK)
        if (!token.isNullOrBlank()) builder.header("X-Device-Token", token)
        if (!etag.isNullOrBlank()) builder.header("If-None-Match", etag)
        return try {
            catalogHttp.newCall(builder.get().build()).execute().use { resp ->
                val returned = resp.header("ETag")?.trim()?.takeIf { it.isNotEmpty() } ?: etag
                if (resp.code == 304) {
                    return@use CloudCatalogResponse(unchanged = true, stamp = sinceMs, etag = returned)
                }
                if (!resp.isSuccessful) {
                    val reason = runCatching { resp.body.string() }
                        .getOrDefault("")
                        .replace(Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+"), "email")
                        .take(120)
                        .replace("\n", " ")
                    com.olympus.iptv.AppLog.info(
                        "Catalog",
                        "Cloud $kind catalog HTTP ${resp.code} credential=${if (token.isNullOrBlank()) "missing" else "saved"} $reason"
                    )
                    if (allowReissue && resp.code == 401 &&
                        (reason.contains("Invalid device token") || reason.contains("Missing X-Device-Token"))
                    ) {
                        val fresh = ensureDeviceToken(email, deviceId, replaceRejected = true)
                        if (!fresh.isNullOrBlank() && fresh != token) {
                            return@use fetchCloudCatalog(email, deviceId, kind, sinceMs, etag, allowReissue = false)
                        }
                    }
                    if (resp.code == 401) pauseCloudAuth()
                    if (BuildConfig.IS_MOBILE_BUILD && resp.code == 404 && allowReissue) {
                        return@use fetchCloudCatalogLegacy(email, deviceId, kind, sinceMs, etag)
                    }
                    return@use null
                }
                val body = resp.body
                val parsed = JsonReader(body.charStream()).use { reader ->
                    parseCloudCatalog(reader)
                }
                if (parsed == null) {
                    com.olympus.iptv.AppLog.info("Catalog", "Cloud $kind catalog reply was not a catalog")
                    return@use null
                }
                parsed.copy(etag = returned)
            }
        } catch (error: Exception) {
            com.olympus.iptv.AppLog.info(
                "Catalog",
                "Cloud $kind catalog failed: ${error.javaClass.simpleName}"
            )
            null
        }
    }

    private fun fetchCloudCatalogLegacy(
        email: String,
        deviceId: String,
        kind: String,
        sinceMs: Long,
        etag: String?
    ): CloudCatalogResponse? {
        val token = ensureDeviceToken(email, deviceId)
        val url = buildString {
            append(baseUrl())
            append("/api/catalog/sync?email=")
            append(enc(email))
            append("&deviceId=")
            append(enc(deviceId))
            append("&kind=")
            append(kind)
            if (sinceMs > 0L) {
                append("&since=")
                append(sinceMs)
            }
        }
        val builder = Request.Builder()
            .url(url)
            .header("X-Device-Id", deviceId)
            .header("Cache-Control", "no-cache")
            .cacheControl(okhttp3.CacheControl.FORCE_NETWORK)
        if (!token.isNullOrBlank()) builder.header("X-Device-Token", token)
        if (!etag.isNullOrBlank()) builder.header("If-None-Match", etag)
        return try {
            catalogHttp.newCall(builder.get().build()).execute().use { resp ->
                val returned = resp.header("ETag")?.trim()?.takeIf { it.isNotEmpty() } ?: etag
                if (resp.code == 304) {
                    return@use CloudCatalogResponse(unchanged = true, stamp = sinceMs, etag = returned)
                }
                if (!resp.isSuccessful) return@use null
                JsonReader(resp.body.charStream()).use { reader -> parseCloudCatalog(reader) }?.copy(etag = returned)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun fetchMobileUuids(email: String, deviceId: String): List<Channel> {
        if (!BuildConfig.IS_MOBILE_BUILD || !cloudKeyReady()) return emptyList()
        val token = ensureDeviceToken(email, deviceId) ?: return emptyList()
        val url = "${baseUrl()}/api/mobile/uuids?email=${enc(email)}&deviceId=${enc(deviceId)}"
        val builder = Request.Builder().url(url).header("X-Device-Id", deviceId)
        builder.header("X-Device-Token", token)
        return try {
            catalogHttp.newCall(builder.get().build()).execute().use { resp ->
                if (resp.code == 404) return@use emptyList()
                if (!resp.isSuccessful) return@use emptyList()
                val parsed = JsonReader(resp.body.charStream()).use { reader -> parseCloudCatalog(reader) }
                parsed?.channels.orEmpty()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun fetchMobilePlayPath(email: String, deviceId: String, channelId: String): String? {
        if (!BuildConfig.IS_MOBILE_BUILD || !cloudKeyReady() || channelId.isBlank()) return null
        val token = ensureDeviceToken(email, deviceId) ?: return null
        val url = "${baseUrl()}/api/mobile/play?email=${enc(email)}&deviceId=${enc(deviceId)}&channelId=${enc(channelId)}"
        val builder = Request.Builder().url(url).header("X-Device-Id", deviceId).header("X-Device-Token", token)
        return try {
            catalogHttp.newCall(builder.get().build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val obj = JsonParser.parseString(resp.body.string()).asJsonObject
                obj.get("playPath")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
            }
        } catch (_: Exception) {
            null
        }
    }

    fun fetchCloudGuide(
        email: String,
        deviceId: String,
        etag: String? = null,
        channelIds: List<String> = emptyList(),
        retainAll: Boolean = false,
        allowReissue: Boolean = true,
        legacy: Boolean = false
    ): XmltvLoad {
        if (!cloudKeyReady()) return XmltvLoad(failed = true)
        if (cloudAuthPaused()) return XmltvLoad(failed = true)
        val ids = channelIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(80)
        val cached = fullGuideIfFresh()
        if (cached != null && ids.isNotEmpty()) {
            val selected = selectGuide(cached.programs, ids, retainAll)
            val programs = if (selected.isNotEmpty() || retainAll) selected else cached.programs
            if (BuildConfig.DEBUG) {
                com.olympus.iptv.AppLog.info(
                    "Guide",
                    "Guide fetch 0ms cache asked=${ids.size} delivered=${cached.delivered} kept=${programs.size}"
                )
            }
            return XmltvLoad(programs = programs, etag = cached.etag, delivered = cached.delivered)
        }
        val token = ensureDeviceToken(email, deviceId)
        if (token.isNullOrBlank()) return XmltvLoad(failed = true)
        val url = buildString {
            append(baseUrl())
            append(if (!legacy && BuildConfig.IS_MOBILE_BUILD && ids.isNotEmpty()) "/api/mobile/epg?email=" else "/api/catalog/epg?email=")
            append(enc(email))
            append("&deviceId=")
            append(enc(deviceId))
            if (ids.isNotEmpty()) {
                append("&ids=")
                append(enc(ids.joinToString(",")))
            }
        }
        val builder = Request.Builder()
            .url(url)
            .header("X-Device-Id", deviceId)
        if (!token.isNullOrBlank()) builder.header("X-Device-Token", token)
        if (ids.isEmpty() && !etag.isNullOrBlank()) builder.header("If-None-Match", etag)
        val startedNs = System.nanoTime()
        fun guideMs() = (System.nanoTime() - startedNs) / 1_000_000L
        val load = runCatching {
            catalogHttp.newCall(builder.get().build()).execute().use { resp ->
                val returned = resp.header("ETag")?.trim()?.takeIf { it.isNotEmpty() } ?: etag
                if (resp.code == 304) {
                    if (BuildConfig.DEBUG) {
                        com.olympus.iptv.AppLog.info("Guide", "Guide fetch ${guideMs()}ms unchanged asked=${ids.size}")
                    }
                    return@use XmltvLoad(unchanged = true, etag = returned)
                }
                if (resp.code == 401 && allowReissue) {
                    val fresh = ensureDeviceToken(email, deviceId, replaceRejected = true)
                    if (!fresh.isNullOrBlank() && fresh != token) {
                        return@use fetchCloudGuide(email, deviceId, etag, channelIds, retainAll, allowReissue = false, legacy = legacy)
                    }
                    pauseCloudAuth()
                }
                if (!legacy && BuildConfig.IS_MOBILE_BUILD && resp.code == 404 && ids.isNotEmpty()) {
                    return@use fetchCloudGuide(email, deviceId, etag, channelIds, retainAll, allowReissue, legacy = true)
                }
                if (!resp.isSuccessful) throw java.io.IOException("Guide HTTP ${resp.code}")
                cloudPausedUntil = 0L
                val seenIds = HashSet<String>()
                val grouped = LinkedHashMap<String, MutableList<EpgProgram>>()
                JsonReader(resp.body.charStream()).use { reader ->
                    if (reader.peek() != JsonToken.BEGIN_OBJECT) return@use XmltvLoad()
                    reader.beginObject()
                    while (reader.hasNext()) {
                        if (reader.nextName() != "programmes" || reader.peek() != JsonToken.BEGIN_ARRAY) {
                            reader.skipValue()
                            continue
                        }
                        reader.beginArray()
                        while (reader.hasNext()) {
                            var channelId = ""
                            var title = ""
                            var start = 0L
                            var end = 0L
                            var description: String? = null
                            reader.beginObject()
                            while (reader.hasNext()) {
                                when (reader.nextName()) {
                                    "channelId", "channel_id" -> channelId = reader.nextStringOrEmpty()
                                    "title" -> title = reader.nextStringOrEmpty()
                                    "startMillis", "start_millis", "start" -> start = reader.nextMillis()
                                    "endMillis", "end_millis", "stop" -> end = reader.nextMillis()
                                    "description" -> {
                                        description = if (reader.peek() == JsonToken.NULL) {
                                            reader.nextNull()
                                            null
                                        } else {
                                            reader.nextStringOrEmpty().ifBlank { null }
                                        }
                                    }
                                    else -> reader.skipValue()
                                }
                            }
                            reader.endObject()
                            if (channelId.isBlank() || title.isBlank() || end <= start) continue
                            seenIds.add(channelId)
                            val bucket = grouped.getOrPut(channelId) { ArrayList() }
                            if (bucket.size < 96) bucket.add(EpgProgram(title, start, end, description))
                        }
                        reader.endArray()
                    }
                    reader.endObject()
                }
                rememberFullGuide(grouped, seenIds.size, ids.size, returned)
                val selected = selectGuide(grouped, ids, retainAll)
                if (BuildConfig.DEBUG) {
                    com.olympus.iptv.AppLog.info(
                        "Guide",
                        "Guide fetch ${guideMs()}ms asked=${ids.size} delivered=${seenIds.size} kept=${selected.size}"
                    )
                }
                XmltvLoad(programs = selected, etag = returned, delivered = seenIds.size)
            }
        }.getOrElse { error ->
            com.olympus.iptv.AppLog.info(
                "Guide",
                "Guide fetch failed in ${guideMs()}ms asked=${ids.size}: ${error.message ?: error.javaClass.simpleName}"
            )
            XmltvLoad(failed = true)
        }
        return load
    }

    fun fetchCloudGuidePages(
        email: String,
        deviceId: String,
        guideIds: List<String>,
        pauseWhile: () -> Boolean = { false }
    ): XmltvLoad {
        val ids = guideIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (ids.isEmpty()) return XmltvLoad(failed = true)
        val merged = LinkedHashMap<String, MutableList<EpgProgram>>()
        var delivered = 0
        var answered = 0
        val chunks = ids.chunked(80)
        try {
            for (chunk in chunks) {
                while (pauseWhile()) {
                    Thread.sleep(400L)
                }
                var load = fetchCloudGuide(email, deviceId, null, chunk, retainAll = true)
                if (load.failed) {
                    Thread.sleep(1200L)
                    load = fetchCloudGuide(email, deviceId, null, chunk, retainAll = true)
                }
                if (load.failed) continue
                answered += 1
                delivered += load.delivered
                for ((id, list) in load.programs) {
                    if (id.isBlank() || list.isEmpty()) continue
                    val bucket = merged.getOrPut(id) { ArrayList() }
                    for (program in list) {
                        if (bucket.size >= 96) break
                        bucket.add(program)
                    }
                }
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            return XmltvLoad(failed = true)
        }
        if (answered == 0) return XmltvLoad(failed = true)
        if (BuildConfig.DEBUG) {
            com.olympus.iptv.AppLog.info(
                "Guide",
                "Cloud guide pages asked=${ids.size} answered=$answered delivered=$delivered"
            )
        }
        return XmltvLoad(programs = merged, delivered = delivered)
    }

    fun refreshCloudCatalog(email: String, deviceId: String): String? {
        if (!cloudKeyReady()) return "Cloud API key is missing from this build"
        val token = ensureDeviceToken(email, deviceId)
        val body = JsonObject().apply {
            addProperty("email", email)
            addProperty("deviceId", deviceId)
        }
        val builder = Request.Builder()
            .url("${baseUrl()}/api/catalog/refresh")
            .header("X-Device-Id", deviceId)
            .post(body.toString().toRequestBody(jsonType))
        if (!token.isNullOrBlank()) builder.header("X-Device-Token", token)
        return runCatching {
            refreshHttp.newCall(builder.build()).execute().use { resp ->
                val text = resp.body.string().orEmpty()
                if (resp.isSuccessful) return@use null
                val message = runCatching {
                    JsonParser.parseString(text).asJsonObject.get("error")?.asString
                }.getOrNull()
                message?.takeIf { it.isNotBlank() } ?: "HTTP ${resp.code}"
            }
        }.getOrElse { error -> error.message ?: "Provider refresh did not finish" }
    }

    private fun parseCloudCatalog(reader: JsonReader): CloudCatalogResponse? {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) return null
        val categories = ArrayList<Category>()
        val channels = ArrayList<Channel>(512)
        var stamp = 0L
        var delta = false
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "categories" -> {
                    if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            parseCategory(reader)?.let { categories.add(it) }
                        }
                        reader.endArray()
                    } else {
                        reader.skipValue()
                    }
                }
                "channels" -> {
                    if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            parseChannel(reader)?.let { channels.add(it) }
                        }
                        reader.endArray()
                    } else {
                        reader.skipValue()
                    }
                }
                "stamp" -> {
                    if (reader.peek() == JsonToken.NULL) {
                        reader.nextNull()
                    } else {
                        stamp = runCatching { reader.nextLong() }.getOrDefault(0L)
                    }
                }
                "delta" -> {
                    delta = if (reader.peek() == JsonToken.NULL) {
                        reader.nextNull()
                        false
                    } else {
                        runCatching { reader.nextBoolean() }.getOrDefault(false)
                    }
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return CloudCatalogResponse(
            categories = categories,
            channels = channels,
            stamp = stamp,
            delta = delta
        )
    }

    private fun parseCategory(reader: JsonReader): Category? {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return null
        }
        var id = ""
        var name = ""
        var kind = ""
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "id" -> id = reader.nextStringOrEmpty()
                "name" -> name = reader.nextStringOrEmpty()
                "kind" -> kind = reader.nextStringOrEmpty()
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return Category(id = id, name = name, kind = contentKind(kind))
    }

    private fun parseChannel(reader: JsonReader): Channel? {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return null
        }
        var id = ""
        var name = ""
        var streamUrl = ""
        var logoUrl: String? = null
        var groupTitle: String? = null
        var categoryId: String? = null
        var kind = ""
        var epgChannelId: String? = null
        var seriesId: String? = null
        var season: Int? = null
        var tvArchive: Boolean? = null
        var tvArchiveDuration: Int? = null
        var number: Int? = null
        var dispatcharrUuid: String? = null
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "id" -> id = reader.nextStringOrEmpty()
                "name" -> name = reader.nextStringOrEmpty()
                "streamUrl" -> streamUrl = reader.nextStringOrEmpty()
                "uuid", "dispatcharrUuid" -> dispatcharrUuid = reader.nextStringOrNull() ?: dispatcharrUuid
                "logoUrl" -> logoUrl = reader.nextStringOrNull()
                "groupTitle" -> groupTitle = reader.nextStringOrNull()
                "categoryId" -> categoryId = reader.nextStringOrNull()
                "kind" -> kind = reader.nextStringOrEmpty()
                "epgChannelId", "epg_channel_id" -> epgChannelId = reader.nextStringOrNull() ?: epgChannelId
                "seriesId" -> seriesId = reader.nextStringOrNull()
                "season" -> {
                    if (reader.peek() == JsonToken.NULL) {
                        reader.nextNull()
                    } else {
                        season = runCatching { reader.nextInt() }.getOrNull()
                    }
                }
                "tvArchive" -> {
                    if (reader.peek() == JsonToken.NULL) {
                        reader.nextNull()
                    } else {
                        tvArchive = runCatching { reader.nextBoolean() }.getOrNull()
                    }
                }
                "tvArchiveDuration" -> {
                    if (reader.peek() == JsonToken.NULL) {
                        reader.nextNull()
                    } else {
                        tvArchiveDuration = runCatching { reader.nextInt() }.getOrNull()
                    }
                }
                "number", "channelNum", "num" -> {
                    val parsed = when (reader.peek()) {
                        JsonToken.NULL -> {
                            reader.nextNull()
                            null
                        }
                        JsonToken.STRING -> reader.nextString().trim().toIntOrNull()
                        JsonToken.NUMBER -> runCatching { reader.nextInt() }.getOrNull()
                        else -> {
                            reader.skipValue()
                            null
                        }
                    }
                    if (parsed != null && parsed > 0) number = parsed
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return Channel(
            id = id,
            name = name,
            streamUrl = streamUrl,
            logoUrl = logoUrl,
            groupTitle = groupTitle,
            categoryId = categoryId,
            kind = contentKind(kind),
            epgChannelId = epgChannelId,
            seriesId = seriesId,
            season = season,
            tvArchive = tvArchive,
            tvArchiveDuration = tvArchiveDuration,
            number = number,
            dispatcharrUuid = dispatcharrUuid
        )
    }

    private fun JsonReader.nextMillis(): Long =
        when (peek()) {
            JsonToken.NULL -> {
                nextNull()
                0L
            }
            JsonToken.STRING -> nextString().trim().toLongOrNull() ?: 0L
            JsonToken.NUMBER -> runCatching { nextLong() }.getOrElse {
                runCatching { nextDouble().toLong() }.getOrDefault(0L)
            }
            else -> {
                skipValue()
                0L
            }
        }

    private fun JsonReader.nextStringOrEmpty(): String =
        when (peek()) {
            JsonToken.NULL -> {
                nextNull()
                ""
            }
            JsonToken.NUMBER -> {
                val value = nextDouble()
                if (value % 1.0 == 0.0) value.toLong().toString() else value.toString()
            }
            JsonToken.BOOLEAN -> nextBoolean().toString()
            else -> nextString()
        }

    private fun JsonReader.nextStringOrNull(): String? =
        nextStringOrEmpty().takeIf { it.isNotBlank() }

    fun uploadErrorLog(
        email: String?,
        deviceId: String,
        tag: String,
        message: String,
        stackTrace: String? = null
    ): Boolean {
        val payload = JsonObject().apply {
            if (!email.isNullOrBlank()) addProperty("email", email)
            addProperty("deviceId", deviceId)
            addProperty("platform", "android")
            addProperty("tag", tag)
            addProperty("message", message)
            if (!stackTrace.isNullOrBlank()) addProperty("stackTrace", stackTrace)
            addProperty("appVersion", BuildConfig.VERSION_NAME)
        }
        return runCatching { postJsonRaw("${baseUrl()}/api/logs/error", payload, null, deviceId) != null }
            .getOrDefault(false)
    }

    private fun contentKind(raw: String): ContentKind =
        if (raw.equals("vod", true) || raw.equals("series", true)) ContentKind.VOD else ContentKind.LIVE

    private fun JsonObject.text(name: String): String =
        get(name)?.takeIf { !it.isJsonNull }?.asString.orEmpty()

    private fun JsonObject.textOrNull(name: String): String? =
        get(name)?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }

    private fun JsonArray?.orEmpty(): List<com.google.gson.JsonElement> =
        if (this == null) emptyList() else this.toList()

    fun fetchRemoteReminders(email: String, deviceId: String): List<RemoteReminder> {
        val token = ensureDeviceToken(email, deviceId)
        val url = "${baseUrl()}/api/reminders?email=${enc(email)}&deviceId=${enc(deviceId)}"
        val arr = getJson(url, token, deviceId)?.getAsJsonArray("reminders") ?: return emptyList()
        val out = ArrayList<RemoteReminder>(arr.size())
        for (el in arr) {
            runCatching { out.add(gson.fromJson(el, RemoteReminder::class.java)) }.let { }
        }
        return out
    }

    fun publishCountries(email: String, deviceId: String, countries: List<CountryOption>) {
        val token = ensureDeviceToken(email, deviceId)
        val payload = JsonObject().apply {
            addProperty("email", email)
            addProperty("deviceId", deviceId)
            add("countries", gson.toJsonTree(countries))
        }
        runCatching { postJson("${baseUrl()}/api/catalog", payload, token, deviceId) }.let { }
    }

    fun publishSnapshot(
        email: String,
        deviceId: String,
        snapshot: CatalogDb.DashboardSnapshot,
        libraryStamp: Long
    ) {
        val token = ensureDeviceToken(email, deviceId)
        val groupsArr = JsonArray()
        for (g in snapshot.groups) {
            groupsArr.add(JsonObject().apply {
                addProperty("id", g.id)
                addProperty("name", g.name)
                addProperty("kind", g.kind)
                addProperty("count", g.count)
                addProperty("countryId", g.countryId)
            })
        }
        val payload = JsonObject().apply {
            addProperty("email", email)
            addProperty("deviceId", deviceId)
            addProperty("libraryStamp", libraryStamp)
            addProperty("channelCount", snapshot.channelCount)
            add("groups", groupsArr)
            add("countries", gson.toJsonTree(snapshot.countries))
        }
        runCatching { postJson("${baseUrl()}/api/catalog", payload, token, deviceId) }.let { }
    }

    data class DvrSeriesRule(
        val id: String = "",
        val titlePattern: String,
        val channelId: String = "",
        val channelName: String = "",
        val leadMinutes: Int = 2,
        val tailMinutes: Int = 5,
        val keepLast: Int = 5,
        val enabled: Boolean = true
    )

    fun walkDispatcharrStream(email: String, deviceId: String, channelId: String): Boolean {
        if (!email.contains("@") || deviceId.isBlank() || channelId.isBlank() || !cloudKeyReady()) return false
        val token = ensureDeviceToken(email, deviceId) ?: return false
        val payload = JsonObject().apply {
            addProperty("email", email)
            addProperty("deviceId", deviceId)
            addProperty("channelId", channelId)
        }
        val mobilePath = "${baseUrl()}/api/mobile/next-stream"
        val sharedPath = "${baseUrl()}/api/dispatcharr/next-stream"
        val path = if (BuildConfig.IS_MOBILE_BUILD) mobilePath else sharedPath
        return runCatching {
            postJsonRaw(path, payload, token, deviceId)
            true
        }.recoverCatching { error ->
            val message = error.message.orEmpty()
            if (BuildConfig.IS_MOBILE_BUILD && message.contains("HTTP 404")) {
                postJsonRaw(sharedPath, payload, token, deviceId)
                return@recoverCatching true
            }
            val rejected = message.contains("HTTP 401")
            if (!rejected) throw error
            val fresh = ensureDeviceToken(email, deviceId, replaceRejected = true) ?: throw error
            postJsonRaw(path, payload, fresh, deviceId)
            true
        }.getOrDefault(false)
    }

    fun fetchAlternateFeeds(email: String, deviceId: String, channelId: String): List<Channel> {
        if (!email.contains("@") || deviceId.isBlank() || channelId.isBlank()) return emptyList()
        val token = ensureDeviceToken(email, deviceId)
        val url = "${baseUrl()}/api/channels/${enc(channelId)}/alternates?email=${enc(email)}&deviceId=${enc(deviceId)}"
        val arr = runCatching { getJson(url, token, deviceId)?.getAsJsonArray("alternates") }.getOrNull() ?: return emptyList()
        val out = ArrayList<Channel>(arr.size())
        for (el in arr) {
            val obj = el.asJsonObject
            val id = obj.get("id")?.takeIf { !it.isJsonNull }?.asString ?: continue
            val name = obj.get("name")?.takeIf { !it.isJsonNull }?.asString ?: continue
            val streamUrl = obj.get("streamUrl")?.takeIf { !it.isJsonNull }?.asString ?: continue
            out.add(
                Channel(
                    id = id,
                    name = name,
                    streamUrl = streamUrl,
                    logoUrl = obj.get("logoUrl")?.takeIf { !it.isJsonNull }?.asString,
                    groupTitle = obj.get("groupTitle")?.takeIf { !it.isJsonNull }?.asString,
                    kind = ContentKind.LIVE
                )
            )
        }
        return out
    }

    fun pushStreamTelemetry(
        email: String,
        deviceId: String,
        channelId: String,
        channelName: String,
        bitrateKbps: Int,
        bufferCount: Int,
        rebufferMs: Int,
        failed: Boolean,
        status: String
    ) {
        if (!email.contains("@") || deviceId.isBlank() || channelId.isBlank()) return
        val token = ensureDeviceToken(email, deviceId)
        val payload = JsonObject().apply {
            addProperty("email", email)
            addProperty("deviceId", deviceId)
            addProperty("channelId", channelId)
            addProperty("channelName", channelName)
            addProperty("bitrateKbps", bitrateKbps)
            addProperty("bufferCount", bufferCount)
            addProperty("rebufferMs", rebufferMs)
            addProperty("failed", failed)
            addProperty("status", status)
        }
        runCatching { postJson("${baseUrl()}/api/telemetry/heartbeat", payload, token, deviceId) }.let { }
    }

    fun fetchDvrRules(email: String, deviceId: String): List<DvrSeriesRule> {
        if (!email.contains("@") || deviceId.isBlank()) return emptyList()
        val token = ensureDeviceToken(email, deviceId)
        val url = "${baseUrl()}/api/dvr/rules?email=${enc(email)}&deviceId=${enc(deviceId)}"
        val arr = runCatching { getJson(url, token, deviceId)?.getAsJsonArray("rules") }.getOrNull() ?: return emptyList()
        return arr.mapNotNull { el ->
            runCatching {
                val o = el.asJsonObject
                DvrSeriesRule(
                    id = o.get("id")?.asString.orEmpty(),
                    titlePattern = o.get("titlePattern")?.asString.orEmpty(),
                    channelId = o.get("channelId")?.takeIf { !it.isJsonNull }?.asString.orEmpty(),
                    channelName = o.get("channelName")?.takeIf { !it.isJsonNull }?.asString.orEmpty(),
                    leadMinutes = o.get("leadMinutes")?.takeIf { !it.isJsonNull }?.asInt ?: 2,
                    tailMinutes = o.get("tailMinutes")?.takeIf { !it.isJsonNull }?.asInt ?: 5,
                    keepLast = o.get("keepLast")?.takeIf { !it.isJsonNull }?.asInt ?: 5,
                    enabled = o.get("enabled")?.takeIf { !it.isJsonNull }?.asBoolean ?: true
                )
            }.getOrNull()
        }
    }

    fun upsertDvrRule(email: String, deviceId: String, rule: DvrSeriesRule): String? {
        if (!email.contains("@") || deviceId.isBlank()) return null
        val token = ensureDeviceToken(email, deviceId)
        val payload = JsonObject().apply {
            addProperty("email", email)
            addProperty("deviceId", deviceId)
            if (rule.id.isNotBlank()) addProperty("id", rule.id)
            addProperty("titlePattern", rule.titlePattern)
            addProperty("channelId", rule.channelId)
            addProperty("channelName", rule.channelName)
            addProperty("leadMinutes", rule.leadMinutes)
            addProperty("tailMinutes", rule.tailMinutes)
            addProperty("keepLast", rule.keepLast)
            addProperty("enabled", rule.enabled)
        }
        return runCatching { postJson("${baseUrl()}/api/dvr/rules", payload, token, deviceId)?.get("id")?.asString }.getOrNull()
    }

    fun exportPlaylistUrl(email: String, deviceId: String, useProxy: Boolean = false): String =
        "${baseUrl()}/api/export/playlist.m3u?email=${enc(email)}&deviceId=${enc(deviceId)}" +
            if (useProxy) "&proxy=1" else ""

    fun exportEpgUrl(email: String, deviceId: String): String =
        "${baseUrl()}/api/export/epg.xml?email=${enc(email)}&deviceId=${enc(deviceId)}"

    private fun getJson(url: String, token: String?, deviceId: String, client: OkHttpClient = http): JsonObject? {
        val builder = Request.Builder().url(url).get().header("X-Device-Id", deviceId)
        if (!token.isNullOrBlank()) builder.header("X-Device-Token", token)
        return client.newCall(builder.build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            JsonParser.parseString(resp.body.string().orEmpty()).asJsonObject
        }
    }

    private fun postJson(url: String, body: JsonObject, token: String?, deviceId: String): JsonObject? =
        postJsonRaw(url, body, token, deviceId)

    private fun postJsonRaw(url: String, body: JsonObject, token: String?, deviceId: String): JsonObject? {
        val builder = Request.Builder()
            .url(url)
            .header("X-Device-Id", deviceId)
            .post(body.toString().toRequestBody(jsonType))
        if (!token.isNullOrBlank()) builder.header("X-Device-Token", token)
        return http.newCall(builder.build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            JsonParser.parseString(resp.body.string().orEmpty()).asJsonObject
        }
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun fullGuideIfFresh(): XmltvLoad? {
        val now = System.currentTimeMillis()
        return synchronized(fullGuideLock) {
            val programs = fullGuidePrograms ?: return@synchronized null
            if (now - fullGuideAt > FULL_GUIDE_KEEP_MS) null
            else XmltvLoad(programs = programs, etag = fullGuideEtag, delivered = fullGuideDelivered)
        }
    }

    private fun rememberFullGuide(
        programs: Map<String, List<EpgProgram>>,
        delivered: Int,
        requested: Int,
        etag: String?
    ) {
        if (delivered <= 0 || (requested > 0 && delivered <= requested + 8)) return
        synchronized(fullGuideLock) {
            fullGuidePrograms = programs
            fullGuideDelivered = delivered
            fullGuideEtag = etag
            fullGuideAt = System.currentTimeMillis()
        }
    }

    private fun selectGuide(
        programs: Map<String, List<EpgProgram>>,
        ids: List<String>,
        retainAll: Boolean
    ): Map<String, List<EpgProgram>> {
        if (retainAll || ids.isEmpty()) return programs
        val keep = HashSet<String>(ids.size * 2)
        for (id in ids) {
            if (id.isNotEmpty()) keep.add(id.lowercase())
        }
        if (keep.isEmpty()) return programs
        val out = LinkedHashMap<String, List<EpgProgram>>()
        for ((id, list) in programs) {
            if (id.lowercase() in keep) out[id] = list
        }
        return out
    }

    companion object {
        private const val FULL_GUIDE_KEEP_MS = 3L * 60_000L
        private val fullGuideLock = Any()
        private var fullGuidePrograms: Map<String, List<EpgProgram>>? = null
        private var fullGuideEtag: String? = null
        private var fullGuideDelivered = 0
        private var fullGuideAt = 0L
        private val missingCloudKeyLogged = java.util.concurrent.atomic.AtomicBoolean(false)
        private val tokenLock = Any()
        @Volatile private var cloudPausedUntil = 0L
        private const val CLOUD_AUTH_PAUSE_MS = 30_000L

        fun cloudAuthPaused(): Boolean = System.currentTimeMillis() < cloudPausedUntil

        private fun pauseCloudAuth() {
            cloudPausedUntil = System.currentTimeMillis() + CLOUD_AUTH_PAUSE_MS
        }

        private val sharedGson get() = com.olympus.iptv.data.AppJson.gson

        private val apiKeyInterceptor = okhttp3.Interceptor { chain ->
            val key = BuildConfig.PORTAL_API_KEY.trim()
            val req = if (key.isNotEmpty() && chain.request().header("X-Olympus-Api-Key") == null) {
                chain.request().newBuilder().header("X-Olympus-Api-Key", key).build()
            } else {
                chain.request()
            }
            chain.proceed(req)
        }

        private val defaultHttp by lazy {
            HttpClients.shared.newBuilder()
                .addInterceptor(apiKeyInterceptor)
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .callTimeout(15, TimeUnit.SECONDS)
                .build()
        }

        private val refreshHttp by lazy {
            HttpClients.shared.newBuilder()
                .addInterceptor(apiKeyInterceptor)
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .callTimeout(0, TimeUnit.SECONDS)
                .build()
        }

        private val catalogHttp by lazy {
            HttpClients.shared.newBuilder()
                .addInterceptor(apiKeyInterceptor)
                .cache(null)
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(90, TimeUnit.SECONDS)
                .callTimeout(0, TimeUnit.SECONDS)
                .build()
        }

        private const val REGISTER_RETRY_MS = 60_000L
        private val registerFailedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

        private val sseHttp by lazy {
            HttpClients.shared.newBuilder()
                .addInterceptor(apiKeyInterceptor)
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .callTimeout(0, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        fun peekDashboardUrl(): String? {
            return DashboardHost.url()
        }
    }
}
