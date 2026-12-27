package com.olympus.iptv.portal

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.LruCache
import java.io.BufferedInputStream
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.olympus.iptv.OlympusIptvApp
import com.olympus.iptv.data.AutoFavorites
import com.olympus.iptv.data.LineupConfig
import com.olympus.iptv.data.NameImages
import com.olympus.iptv.data.RecordingBook
import com.olympus.iptv.data.PlaylistStore
import com.olympus.iptv.data.PlaylistType
import com.olympus.iptv.data.SavedPlaylist
import com.olympus.iptv.data.SmbSettings
import com.olympus.iptv.playlist.CatalogDb
import com.olympus.iptv.playlist.CatalogIngest
import com.olympus.iptv.playlist.GroupLock
import com.olympus.iptv.playlist.HttpClients
import com.olympus.iptv.playlist.PlaylistLoader
import com.olympus.iptv.playlist.XtreamClient
import com.olympus.iptv.ui.player.StreamSessions
import com.olympus.iptv.record.RecordingFiles
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.GZIPOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request

object DashboardHost {
    const val PORT = 8765
    private const val MAX_JSON_BYTES = 512 * 1024
    private const val MAX_RECORDING_BYTES = 256 * 1024 * 1024
    private const val MAX_LOGO_BYTES = 1_500_000L
    private const val LOGO_ALLOW_CAP = 2_000
    @Volatile var port: Int = PORT
    @Volatile private var hostName: String = ""
    @Volatile private var server: ServerSocket? = null
    private val urlListeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val started = AtomicBoolean(false)
    @Volatile private var plexPin: PlexPin? = null
    private val gson get() = com.olympus.iptv.data.AppJson.gson
    private val requestGzip = ThreadLocal.withInitial { false }
    private val requestValidator = ThreadLocal<String?>()
    private val removed = ConcurrentHashMap<String, MutableList<String>>()
    private val logoAllow = ConcurrentHashMap<String, Boolean>()
    @Volatile private var appContext: Context? = null
    @Volatile private var page: ByteArray? = null
    @Volatile private var pageGzip: ByteArray? = null
    @Volatile private var logo: ByteArray? = null
    @Volatile private var cachedDeviceId: String? = null
    private val logoMemCache = object : LruCache<String, Pair<String, ByteArray>>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Pair<String, ByteArray>): Int = value.second.size
    }
    private data class GuideHold(
        val playlistId: String,
        val stamp: Long,
        val rows: List<AutoFavorites.GuideChannel>
    )
    @Volatile private var guideHold: GuideHold? = null
    @Volatile private var catalogHold: Pair<CatalogDb.DashboardSnapshot, Map<String, Any>>? = null

    private val workers by lazy {
        val lowRam = appContext?.let { com.olympus.iptv.ui.DeviceForm.isLowRam(it) } == true
        java.util.concurrent.ThreadPoolExecutor(
            if (lowRam) 1 else 2,
            if (lowRam) 4 else 8,
            30L,
            TimeUnit.SECONDS,
            java.util.concurrent.LinkedBlockingQueue()
        ) { runnable ->
            Thread(runnable, "dashboard-http").apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }
    }
    private val logoWorkers by lazy {
        val lowRam = appContext?.let { com.olympus.iptv.ui.DeviceForm.isLowRam(it) } == true
        java.util.concurrent.ThreadPoolExecutor(
            if (lowRam) 1 else 2,
            if (lowRam) 2 else 3,
            30L,
            TimeUnit.SECONDS,
            java.util.concurrent.LinkedBlockingQueue()
        ) { runnable ->
            Thread(runnable, "dashboard-logo").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY + 1
            }
        }.apply { allowCoreThreadTimeOut(true) }
    }
    private val logoFetchLimiter = java.util.concurrent.Semaphore(3)
    private val logos by lazy {
        com.olympus.iptv.playlist.HttpClients.shared.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    fun start(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val app = context.applicationContext
        appContext = app
        watchNetwork(app)
        thread(name = "dashboard-accept", isDaemon = true) {
            try {
                while (started.get()) {
                    val socket = openFreePort()
                    if (socket == null) {
                        started.set(false)
                        com.olympus.iptv.AppLog.error("Dashboard", "The dashboard did not start")
                        return@thread
                    }
                    server = socket
                    refreshAddress()
                    com.olympus.iptv.AppLog.info("Dashboard", "Listening on ${url()}")
                    while (started.get() && socket === server && !socket.isClosed) {
                        val client = try {
                            socket.accept()
                        } catch (_: Exception) {
                            break
                        }
                        runCatching { client.tcpNoDelay = true }.let { }
                        com.olympus.iptv.vpn.AppTunnel.protect(client)
                        workers.execute {
                            var handed = false
                            try {
                                handed = handle(app, client)
                            } catch (error: Throwable) {
                                if (error is java.net.SocketTimeoutException || error.cause is java.net.SocketTimeoutException) {

                                } else {
                                    com.olympus.iptv.AppLog.error("Dashboard", "Request failed", error)
                                    runCatching {
                                        writeBytes(client, 500, "text/plain; charset=utf-8", "Dashboard error\n".toByteArray(), "no-store")
                                    }.let { }
                                }
                            } finally {
                                if (!handed) {
                                    try {
                                        client.close()
                                    } catch (_: Exception) {
                                    }
                                }
                            }
                        }
                    }
                    if (server === socket) server = null
                    runCatching { socket.close() }.let { }
                }
            } catch (error: Throwable) {
                com.olympus.iptv.AppLog.error("Dashboard", "The dashboard stopped", error)
            }
        }
    }

    fun addUrlListener(listener: (String) -> Unit) {
        urlListeners.add(listener)
    }

    fun removeUrlListener(listener: (String) -> Unit) {
        urlListeners.remove(listener)
    }

    fun ensureReachable(): String {
        val current = server
        if (current != null && (current.isClosed || !current.isBound)) {
            runCatching { current.close() }.let { }
        }
        val deadline = System.currentTimeMillis() + 1_500L
        while (System.currentTimeMillis() < deadline) {
            val next = server
            if (next != null && next.isBound && !next.isClosed) break
            try {
                Thread.sleep(40)
            } catch (_: InterruptedException) {
                break
            }
        }
        refreshAddress()
        return url()
    }

    fun url(): String {
        val host = hostName.ifBlank { "127.0.0.1" }
        return "http://$host:$port"
    }

    private fun openFreePort(): ServerSocket? {
        val choices = ArrayList<Int>()
        choices.add(PORT)
        for (extra in 8766..8776) choices.add(extra)
        choices.add(8787)
        choices.add(8910)
        choices.add(9091)
        for (candidate in choices.distinct()) {
            if (portOpen("127.0.0.1", candidate)) {
                com.olympus.iptv.AppLog.info("Dashboard", "Port $candidate is already reachable, choosing another")
                continue
            }
            try {
                val socket = ServerSocket()
                socket.reuseAddress = false
                socket.bind(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0)), candidate))
                port = candidate
                return socket
            } catch (error: Exception) {
                com.olympus.iptv.AppLog.error("Dashboard", "Port $candidate is already in use", error)
            }
        }
        return null
    }

    private fun portOpen(host: String, candidate: Int): Boolean {
        if (candidate <= 0) return false
        return try {
            Socket().use { socket ->
                com.olympus.iptv.vpn.AppTunnel.protect(socket)
                socket.connect(InetSocketAddress(host, candidate), 250)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun watchNetwork(context: Context) {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching {
            manager.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    workers.execute { refreshAddress() }
                }

                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    workers.execute { refreshAddress() }
                }
            })
        }.let { }
    }

    private fun refreshAddress() {
        val options = rankedSites()
        val listening = server?.let { it.isBound && !it.isClosed } == true
        val reachable = if (listening) options else options.filter { portOpen(it.second, port) }
        val chosen = (if (reachable.isNotEmpty()) reachable else options)
            .minByOrNull { it.first }
            ?.second
            ?: "127.0.0.1"
        if (chosen == hostName) return
        hostName = chosen
        publishUrl()
    }

    private fun publishUrl() {
        val next = url()
        for (listener in urlListeners) {
            runCatching { listener(next) }.let { }
        }
    }

    private fun rankedSites(): List<Pair<Int, String>> {
        val ranked = ArrayList<Pair<Int, String>>()
        linkAddress()?.let { ranked.add(0 to it) }
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return ranked.distinctBy { it.second }
        for (nic in interfaces) {
            if (!nic.isUp || nic.isLoopback) continue
            val name = nic.name.lowercase(Locale.US)
            val rank = when {
                name.contains("wlan") || name.contains("wifi") -> 0
                name.contains("eth") -> 1
                else -> 2
            }
            for (address in nic.inetAddresses) {
                val host = ipv4Site(address) ?: continue
                ranked.add(rank to host)
            }
        }
        return ranked.distinctBy { it.second }
    }

    private fun linkAddress(): String? {
        val context = appContext ?: return null
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        @Suppress("DEPRECATION")
        val networks = buildList {
            manager.activeNetwork?.let { add(it) }
            addAll(manager.allNetworks)
        }
        val ranked = ArrayList<Pair<Int, String>>()
        for (network in networks.distinct()) {
            val props = manager.getLinkProperties(network) ?: continue
            val capabilities = manager.getNetworkCapabilities(network)
            val rank = when {
                capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> 0
                capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> 1
                else -> 2
            }
            for (link in props.linkAddresses) {
                val host = ipv4Site(link.address) ?: continue
                ranked.add(rank to host)
            }
        }
        return ranked.minByOrNull { it.first }?.second
    }

    private fun ipv4Site(address: InetAddress): String? {
        val host = address.hostAddress?.removePrefix("::ffff:")?.substringBefore('%') ?: return null
        val parts = host.split('.')
        if (parts.size != 4 || parts.any { it.toIntOrNull() == null }) return null
        val first = parts[0].toInt()
        val second = parts[1].toInt()
        val site = first == 10 ||
            (first == 172 && second in 16..31) ||
            (first == 192 && second == 168)
        if (!site || host == "127.0.0.1") return null
        return host
    }

    private fun handle(context: Context, socket: Socket): Boolean {
        if (!privateClient(socket.inetAddress)) {
            writeJson(socket, 403, mapOf("error" to "Dashboard is only available on the home network"))
            return false
        }
        socket.soTimeout = 8000
        val input = BufferedInputStream(socket.getInputStream(), 8192)
        val headerText = readHeader(input) ?: return false
        val lines = headerText.split("\r\n")
        val request = lines.firstOrNull()?.split(" ") ?: return false
        if (request.size < 2) return false
        val method = request[0]
        val rawPath = request[1]
        val path = rawPath.substringBefore("?")
        val query = decodeQuery(rawPath.substringAfter("?", ""))
        val headers = HashMap<String, String>()
        for (line in lines.drop(1)) {
            val split = line.indexOf(':')
            if (split > 0) headers[line.substring(0, split).trim().lowercase(Locale.US)] = line.substring(split + 1).trim()
        }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        if (method == "PUT" && path == "/api/recordings/file") {
            if (length <= 0 || length > MAX_RECORDING_BYTES) {
                writeJson(socket, 413, mapOf("error" to "Recording upload is too large"))
                return false
            }
            writeRecording(context, socket, query, input, length)
            return false
        }
        if (length > MAX_JSON_BYTES) {
            writeJson(socket, 413, mapOf("error" to "Request is too large"))
            return false
        }
        val body = if (length > 0) readBytes(input, length) else ByteArray(0)
        requestGzip.set(headers["accept-encoding"].orEmpty().contains("gzip", ignoreCase = true))
        requestValidator.set(headers["if-none-match"])
        if (method == "GET" && path == "/api/logo") {
            requestGzip.set(false)
            logoWorkers.execute {
                try {
                    val app = context as? OlympusIptvApp ?: (context.applicationContext as OlympusIptvApp)
                    serveLogo(app, socket, query["u"].orEmpty())
                } catch (error: Throwable) {
                    com.olympus.iptv.AppLog.error("Dashboard", "Logo request failed", error)
                } finally {
                    try {
                        socket.close()
                    } catch (_: Exception) {
                    }
                }
            }
            return true
        }
        try {
            route(context, socket, method, path, query, body)
        } finally {
            requestGzip.set(false)
            requestValidator.set(null)
        }
        return false
    }

    private fun route(
        context: Context,
        socket: Socket,
        method: String,
        path: String,
        query: Map<String, String>,
        body: ByteArray
    ) {
        val app = context as? OlympusIptvApp ?: (context.applicationContext as OlympusIptvApp)
        when {
            method == "GET" && (path == "/" || path == "/index.html") -> writePortalPage(socket, context)
            method == "GET" && path == "/logo.png" -> writeBytes(socket, 200, "image/png", logoBytes(context), "public, max-age=86400", allowGzip = false)
            method == "GET" && path == "/api/info" -> {
                val app = context.applicationContext as? OlympusIptvApp
                val configured = app != null && session(app) != null
                val devId = if (app != null) runBlocking { app.playlistStore.deviceId() } else ""
                writeJson(
                    socket,
                    200,
                    mapOf(
                        "url" to url(),
                        "urls" to listOf(url()),
                        "privateNetwork" to true,
                        "configured" to configured,
                        "deviceId" to devId
                    )
                )
            }
            method == "GET" && path == "/api/logs" -> {
                val files = com.olympus.iptv.AppLog.list().map {
                    mapOf("name" to it.name, "bytes" to it.bytes, "current" to it.current)
                }
                writeJson(socket, 200, mapOf("files" to files))
            }
            method == "GET" && path == "/api/log" -> {
                val requested = query["name"]
                val name = com.olympus.iptv.AppLog.downloadName(requested)
                if (!requested.isNullOrBlank() && name == null) {
                    writeBytes(socket, 404, "text/plain; charset=utf-8", "Not found\n".toByteArray(), "no-store")
                } else {
                    val recorded = com.olympus.iptv.AppLog.read(name)
                    val body = if (recorded.isEmpty()) "No errors have been recorded yet.\n".toByteArray() else recorded
                    writeBytes(socket, 200, "text/plain; charset=utf-8", body, "no-store", name ?: "olympus-iptv-log.txt")
                }
            }
            method == "GET" && path == "/api/setup" -> setupStatus(app, socket)
            method == "POST" && path == "/api/setup" -> setupAccount(app, socket, json(body))
            method == "GET" && path == "/api/logo" -> serveLogo(app, socket, query["u"].orEmpty())
            method == "POST" && path == "/api/register" -> register(app, socket, json(body))
            method == "POST" && path == "/api/devices" -> devices(app, socket, json(body))
            method == "POST" && path == "/api/devices/delete" -> deleteDevice(app, socket, json(body))
            method == "POST" && path == "/api/devices/clone" -> cloneDevice(app, socket, json(body))
            method == "POST" && path == "/api/login" -> login(app, socket, json(body))
            method == "GET" && path == "/api/favorites" -> favorites(app, socket, query["email"], query["deviceId"])
            method == "POST" && path == "/api/favorites" -> saveFavorites(app, socket, json(body))
            method == "POST" && path == "/api/favorites/auto" -> autoFavorites(app, socket, json(body))
            method == "GET" && path == "/api/catalog/search" -> search(app, socket, query)
            method == "GET" && path == "/api/catalog/group" -> group(app, socket, query)
            method == "POST" && path == "/api/catalog" -> writeJson(socket, 200, mapOf("ok" to true))
            method == "GET" && path == "/api/profile" -> profile(app, socket, query["email"], query["deviceId"])
            method == "POST" && path == "/api/profile" -> restoreProfile(app, socket, json(body))
            method == "GET" && path == "/api/lineup" -> lineup(app, socket, query["email"], query["deviceId"])
            method == "POST" && path == "/api/lineup" || method == "PUT" && path == "/api/lineup" -> saveLineup(app, socket, json(body))
            method == "POST" && path == "/api/names/strip-images" -> strip(app, socket, json(body))
            method == "POST" && path == "/api/groups/rename" -> renameGroups(app, socket, json(body))
            method == "POST" && path == "/api/sanitize/channels" -> sanitizeChannels(app, socket, json(body))
            method == "POST" && path == "/api/sanitize/groups" -> sanitizeGroups(app, socket, json(body))
            method == "POST" && path == "/api/sanitize" -> sanitize(app, socket, json(body))
            method == "POST" && path == "/api/epg/parse" -> parseGuideNames(app, socket, json(body))
            method == "GET" && path == "/api/recordings" -> recordings(app, socket, query["email"], query["deviceId"])
            method == "POST" && path == "/api/recordings" -> saveRecordings(app, socket, json(body))
            method == "GET" && path == "/api/recordings/file" -> readRecording(app, socket, query)
            method == "POST" && path == "/api/recordings/delete-file" -> deleteRecording(app, socket, json(body))
            method == "POST" && path == "/api/recordings/cloud/auth/start" -> cloudAuthStart(app, socket, json(body))
            method == "POST" && path == "/api/recordings/cloud/auth/poll" -> cloudAuthPoll(app, socket, json(body))
            method == "POST" && path == "/api/recordings/cloud/disconnect" -> cloudDisconnect(app, socket, json(body))
            method == "POST" && path == "/api/recordings/cloud/upload" -> cloudUploadExisting(app, socket, json(body))
            method == "GET" && path == "/api/pro" -> proState(app, socket, query["email"], query["deviceId"])
            method == "POST" && path == "/api/pro" -> saveProState(app, socket, json(body))
            method == "GET" && path == "/api/diagnostics" -> writeJson(socket, 200, mapOf("ok" to true, "diagnostics" to com.olympus.iptv.ui.DeviceCompat.diagnostics(app)))
            method == "GET" && path == "/api/live-status" -> liveStatus(app, socket)
            method == "POST" && path == "/api/sync/now" -> forceSyncNow(app, socket, json(body))
            method == "POST" && path == "/api/playlist/remove" -> removePlaylist(app, socket, json(body))
            method == "GET" && path == "/api/downloads" -> listDownloads(app, socket, query["email"], query["deviceId"])
            method == "POST" && path == "/api/downloads/start" -> startDownload(app, socket, json(body))
            method == "POST" && path == "/api/downloads/delete" -> deleteDownload(app, socket, json(body))
            method == "GET" && path == "/api/backup/export" -> exportBackup(app, socket, query["email"], query["deviceId"])
            method == "POST" && path == "/api/backup/import" -> importBackup(app, socket, json(body))
            method == "GET" && path == "/api/reminders" -> reminders(app, socket, query["email"], query["deviceId"])
            method == "POST" && path == "/api/reminders/update" -> reminderUpdate(app, socket, json(body))
            method == "POST" && path == "/api/reminders/delete" -> reminderDelete(app, socket, json(body))
            method == "GET" && path == "/api/sources" -> sources(app, socket, query["email"], query["deviceId"])
            method == "POST" && path == "/api/sources" -> saveSources(app, socket, json(body))
            method == "GET" && path == "/api/vpn" -> writeJson(socket, 200, com.olympus.iptv.vpn.VpnDesk.status(app))
            method == "POST" && path == "/api/vpn/session" -> vpnSignIn(app, socket, json(body))
            method == "POST" && path == "/api/vpn/connect" -> vpnConnect(app, socket, json(body))
            method == "POST" && path == "/api/vpn/disconnect" -> vpnDisconnect(app, socket, json(body))
            method == "POST" && path == "/api/remote" -> {
                val payload = json(body)
                val action = payload.get("action")?.asString.orEmpty()
                val text = payload.get("text")?.asString.orEmpty()
                val delivered = RemotePad.post(action, text)
                if (action.trim().equals("play", ignoreCase = true) && text.isNotBlank() && RemotePad.commands.subscriptionCount.value == 0) {
                    app.appScope.launch {
                        val resolved = RemotePad.resolveChannel(app, null, text) ?: return@launch
                        val (savedId, channel) = resolved
                        if (channel.streamUrl.isNotBlank()) {
                            val intent = com.olympus.iptv.ui.player.PlayerActivity.intent(
                                app,
                                channel,
                                "",
                                "",
                                0,
                                savedId
                            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            runCatching { app.startActivity(intent) }.let { }
                        }
                    }
                }
                writeJson(socket, 200, mapOf("ok" to true, "delivered" to delivered))
            }
            method == "GET" && path == "/api/remote/favorites" -> remoteFavorites(app, socket)
            method == "POST" && path == "/api/remote/favorites" -> saveRemoteFavorites(app, socket, json(body))
            method == "GET" && path == "/api/streams" -> activeStreams(app, socket)
            method == "GET" && path == "/api/stream/probe" -> probeStream(app, socket, query["channelId"].orEmpty())
            method == "POST" && path == "/api/refresh" -> triggerCatalogRefresh(app, socket, json(body))
            method == "POST" && path == "/api/stream/health/clear" -> clearDeadStreams(app, socket, json(body))
            else -> writeJson(socket, 404, mapOf("error" to "Not found"))
        }
    }

    private fun triggerCatalogRefresh(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        if (gate(app, text(body, "email"), text(body, "deviceId")) == null) {
            writeJson(socket, 400, mapOf("error" to "Email and device ID are required"))
            return
        }
        val playlist = runBlocking { app.playlistStore.playlists.first().firstOrNull() }
        if (playlist == null) {
            writeJson(socket, 404, mapOf("error" to "No playlist configured on this device"))
            return
        }
        if (app.playbackHoldsDevice()) {
            writeJson(socket, 200, mapOf("ok" to true, "running" to false, "message" to "Live playback is using the device. Catalog sync will wait."))
            return
        }
        if (app.catalogRefresh?.isActive == true) {
            writeJson(socket, 200, mapOf("ok" to true, "running" to true, "message" to "Catalog sync is already running on the TV."))
            return
        }
        com.olympus.iptv.playlist.CatalogIngest.start(app, playlist)
        writeJson(socket, 200, mapOf("ok" to true, "running" to true, "message" to "Started full catalog sync on the TV."))
    }

    private fun clearDeadStreams(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        if (gate(app, text(body, "email"), text(body, "deviceId")) == null) {
            writeJson(socket, 400, mapOf("error" to "Email and device ID are required"))
            return
        }
        val playlist = runBlocking { app.playlistStore.playlists.first().firstOrNull() }
        if (playlist != null) {
            runCatching {
                app.catalogDb.writableDatabase.delete("stream_health", "playlist_id=?", arrayOf(playlist.id))
                app.catalogDb.invalidateDeadCache()
            }.let { }
        }
        writeJson(socket, 200, mapOf("ok" to true))
    }

    private fun probeStream(app: OlympusIptvApp, socket: Socket, channelId: String) {
        if (channelId.isBlank()) {
            writeJson(socket, 400, mapOf("ok" to false, "error" to "Missing channelId"))
            return
        }
        val playlist = runBlocking { app.playlistStore.playlists.first().firstOrNull() }
        val channel = playlist?.let { saved ->
            runCatching {
                app.catalogDb.readChannel(saved.id, com.olympus.iptv.playlist.CatalogDb.LIVE, channelId)
                    ?: app.catalogDb.readChannel(saved.id, com.olympus.iptv.playlist.CatalogDb.VOD, channelId)
            }.getOrNull()
        }
        val url = channel?.streamUrl.orEmpty()
        if (url.isBlank()) {
            writeJson(socket, 404, mapOf("ok" to false, "error" to "Stream not found"))
            return
        }
        val started = android.os.SystemClock.elapsedRealtime()
        val client = HttpClients.shared.newBuilder()
            .connectTimeout(2500, java.util.concurrent.TimeUnit.MILLISECONDS)
            .readTimeout(2500, java.util.concurrent.TimeUnit.MILLISECONDS)
            .build()
        fun statusFor(target: String): Int = runCatching {
            val req = okhttp3.Request.Builder().url(target).header("Range", "bytes=0-1023").get().build()
            client.newCall(req).execute().use { resp -> resp.code }
        }.getOrDefault(0)
        val code = statusFor(url)
        val playlistStatus = if (url.substringBefore('?').endsWith(".ts", ignoreCase = true)) {
            val stem = url.substringBefore('?').dropLast(3) + ".m3u8"
            val query = if (url.contains('?')) "?" + url.substringAfter('?') else ""
            statusFor(stem + query)
        } else {
            0
        }
        val latencyMs = android.os.SystemClock.elapsedRealtime() - started
        val ok = code in 200..399 || playlistStatus in 200..399
        writeJson(socket, 200, mapOf(
            "ok" to ok,
            "status" to code,
            "playlist" to playlistStatus,
            "latencyMs" to latencyMs,
            "name" to channel?.name.orEmpty()
        ))
    }

    @Volatile private var cachedWanIp: String = ""
    @Volatile private var cachedWanIpAt: Long = 0L

    fun cachedWanIp(): String = cachedWanIp

    private fun wanAddress(): String {
        val now = System.currentTimeMillis()
        if (cachedWanIp.isNotBlank() && now - cachedWanIpAt < 5L * 60L * 1000L) return cachedWanIp
        val endpoints = arrayOf("https://api.ipify.org", "https://icanhazip.com")
        val client = HttpClients.shared.newBuilder()
            .connectTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        for (url in endpoints) {
            val found = runCatching {
                val req = okhttp3.Request.Builder().url(url).get().build()
                client.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) "" else res.body.string().trim()
                }
            }.getOrDefault("")
            if (found.isNotBlank() && found.length <= 45 && !found.contains('<')) {
                cachedWanIp = found
                cachedWanIpAt = now
                return found
            }
        }
        return cachedWanIp
    }

    private fun activeStreams(app: OlympusIptvApp, socket: Socket) {
        val playlist = runBlocking { app.playlistStore.playlists.first().firstOrNull() }
        val status = playlist?.let { saved ->
            runCatching { runBlocking { XtreamClient().accountStatus(saved) } }.getOrNull()
        }
        val lanIp = linkAddress().orEmpty()
        val wanIp = wanAddress()
        val displayIp = wanIp.ifBlank { lanIp }
        val vpn = runCatching { com.olympus.iptv.vpn.VpnDesk.status(app) }.getOrDefault(emptyMap())
        val local = StreamSessions.list().map { row ->
            mapOf("ip" to displayIp, "name" to row.name, "role" to row.role, "source" to "This TV")
        }
        val remote = status?.connections.orEmpty().map { (address, name) ->
            mapOf("ip" to address, "name" to name, "role" to "", "source" to "Provider")
        }
        writeJson(socket, 200, mapOf(
            "deviceIp" to displayIp,
            "wanIp" to wanIp,
            "lanIp" to lanIp,
            "vpnConnected" to (vpn["connected"] == true),
            "vpnCity" to (vpn["city"]?.toString().orEmpty()),
            "providerStatus" to (status?.status ?: "—"),
            "providerExpires" to (status?.expires ?: "—"),
            "providerActive" to (status?.activeConnections ?: "—"),
            "providerMax" to (status?.maxConnections ?: "—"),
            "streams" to (remote.ifEmpty { local }),
            "local" to local,
            "providerListedIps" to remote.isNotEmpty()
        ))
    }

    private fun vpnSignIn(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        if (gate(app, text(body, "email"), text(body, "deviceId")) == null) {
            writeJson(socket, 400, mapOf("error" to "Email and device ID are required"))
            return
        }
        val result = runCatching {
            com.olympus.iptv.vpn.VpnDesk.signIn(
                app,
                text(body, "provider"),
                text(body, "username"),
                text(body, "password"),
                text(body, "code"),
                text(body, "profile")
            )
        }
        result.onSuccess {
            cachedWanIp = ""
            cachedWanIpAt = 0L
            val payload = com.olympus.iptv.vpn.VpnDesk.status(app).toMutableMap()
            payload["ok"] = true
            writeJson(socket, 200, payload)
        }
        result.onFailure { error ->
            val message = if (error is com.olympus.iptv.vpn.VpnAuthException) error.message else null
            writeJson(socket, 400, mapOf("error" to (message ?: "The VPN service refused the sign-in.")))
        }
    }

    private fun reminders(app: OlympusIptvApp, socket: Socket, email: String?, deviceId: String?) {
        if (gate(app, email, deviceId) == null) {
            writeJson(socket, 400, mapOf("error" to "Email and device ID are required"))
            return
        }
        writeJson(socket, 200, mapOf("reminders" to reminderRows(app)))
    }

    private fun reminderUpdate(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        if (gate(app, text(body, "email"), text(body, "deviceId")) == null) {
            writeJson(socket, 400, mapOf("error" to "Email and device ID are required"))
            return
        }
        val minutes = text(body, "minutes").toIntOrNull() ?: 0
        if (minutes != 15 && minutes != 30 && minutes != 45 && minutes != 60) {
            writeJson(socket, 400, mapOf("error" to "Choose 15, 30, 45, or 60 minutes."))
            return
        }
        val updated = com.olympus.iptv.remind.ReminderStore.retimed(app, text(body, "id"), minutes)
        if (updated == null) {
            writeJson(socket, 400, mapOf("error" to "That reminder is gone."))
            return
        }
        com.olympus.iptv.remind.ReminderClock.arm(app)
        writeJson(socket, 200, mapOf("ok" to true, "reminders" to reminderRows(app)))
    }

    private fun reminderDelete(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        if (gate(app, text(body, "email"), text(body, "deviceId")) == null) {
            writeJson(socket, 400, mapOf("error" to "Email and device ID are required"))
            return
        }
        com.olympus.iptv.remind.ReminderStore.remove(app, text(body, "id"))
        com.olympus.iptv.remind.ReminderClock.arm(app)
        writeJson(socket, 200, mapOf("ok" to true, "reminders" to reminderRows(app)))
    }

    private fun reminderRows(app: OlympusIptvApp): List<Map<String, Any?>> {
        return com.olympus.iptv.remind.ReminderStore.listed(app).map { item ->
            mapOf(
                "id" to item.id.orEmpty(),
                "channelNumber" to (item.channelNumber ?: 0),
                "channelName" to item.channelName.orEmpty(),
                "title" to item.title.orEmpty(),
                "startMillis" to (item.startMillis ?: 0L),
                "leadMinutes" to (item.leadMinutes ?: 0)
            )
        }
    }

    private fun vpnConnect(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        if (gate(app, text(body, "email"), text(body, "deviceId")) == null) {
            writeJson(socket, 400, mapOf("error" to "Email and device ID are required"))
            return
        }
        val result = runCatching {
            com.olympus.iptv.vpn.VpnDesk.connect(app, text(body, "cityId"), text(body, "backupCityId"))
        }
        result.onSuccess { needsConsent ->
            val payload = com.olympus.iptv.vpn.VpnDesk.status(app).toMutableMap()
            payload["ok"] = true
            payload["needsConsent"] = needsConsent
            writeJson(socket, 200, payload)
        }
        result.onFailure { error ->
            val message = if (error is com.olympus.iptv.vpn.VpnAuthException) error.message else null
            writeJson(socket, 400, mapOf("error" to (message ?: "The VPN service refused the sign-in.")))
        }
    }

    private fun vpnDisconnect(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        if (gate(app, text(body, "email"), text(body, "deviceId")) == null) {
            writeJson(socket, 400, mapOf("error" to "Email and device ID are required"))
            return
        }
        com.olympus.iptv.vpn.VpnDesk.disconnect(app)
        val payload = com.olympus.iptv.vpn.VpnDesk.status(app).toMutableMap()
        payload["ok"] = true
        writeJson(socket, 200, payload)
    }

    private fun register(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        val gate = gate(app, text(body, "email"), text(body, "deviceId"))
        if (gate == null) {
            writeJson(socket, 400, mapOf("error" to "Email and device ID are required"))
            return
        }
        writeJson(socket, 200, mapOf("ok" to true, "devices" to listOf(gate.deviceId)))
    }

    private fun fetchMergedDevices(
        app: OlympusIptvApp,
        saved: String,
        deviceId: String,
        lineup: LineupConfig
    ): List<Map<String, Any?>> {
        val merged = LinkedHashMap<String, Map<String, Any?>>()
        merged[deviceId] = mapOf(
            "id" to deviceId,
            "name" to "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim(),
            "local" to true,
            "hiddenCountries" to lineup.hiddenCountries.orEmpty().size,
            "hiddenGroups" to lineup.hiddenGroups.orEmpty().size,
            "hiddenChannels" to lineup.hiddenChannels.orEmpty().size
        )

        val cloudBase = com.olympus.iptv.BuildConfig.PORTAL_CLOUD_URL.trim().trimEnd('/')
        if (cloudBase.startsWith("http") && saved.isNotBlank() && deviceId.isNotBlank()) {
            runCatching {
                val token = com.olympus.iptv.playlist.LineupClient(app).ensureDeviceToken(saved, deviceId)
                val quickHttp = com.olympus.iptv.playlist.HttpClients.shared.newBuilder()
                    .connectTimeout(3000, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .readTimeout(3500, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .build()
                val reqBody = gson.toJson(mapOf("email" to saved, "deviceId" to deviceId))
                    .toRequestBody("application/json; charset=utf-8".toMediaType())
                val apiKey = com.olympus.iptv.BuildConfig.PORTAL_API_KEY.trim()
                val reqBuilder = Request.Builder()
                    .url("$cloudBase/api/devices")
                    .header("X-Device-Id", deviceId)
                    .post(reqBody)
                if (!token.isNullOrBlank()) reqBuilder.header("X-Device-Token", token)
                if (apiKey.isNotEmpty()) reqBuilder.header("X-Olympus-Api-Key", apiKey)
                val req = reqBuilder.build()
                quickHttp.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val root = JsonParser.parseString(resp.body.string().orEmpty()).asJsonObject
                    val arr = root.getAsJsonArray("devices") ?: return@use
                    for (el in arr) {
                        val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                        val id = obj.get("id")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
                        if (id.isBlank() || merged.containsKey(id)) continue
                        merged[id] = mapOf(
                            "id" to id,
                            "name" to (obj.get("name")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() } ?: id),
                            "local" to false,
                            "hiddenCountries" to (obj.get("hiddenCountries")?.takeIf { !it.isJsonNull }?.asInt ?: 0),
                            "hiddenGroups" to (obj.get("hiddenGroups")?.takeIf { !it.isJsonNull }?.asInt ?: 0),
                            "hiddenChannels" to (obj.get("hiddenChannels")?.takeIf { !it.isJsonNull }?.asInt ?: 0)
                        )
                    }
                }
            }.let { }
        }
        return merged.values.toList()
    }

    private fun devices(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        val email = text(body, "email").trim().lowercase()
        val session = session(app)
        val saved = session?.email?.trim()?.lowercase().orEmpty()
        if (session == null || saved.isBlank() || email != saved) {
            writeJson(socket, 401, mapOf("error" to "That email is not on a TV yet. Open Olympus-IPTV once with this email."))
            return
        }
        val deviceId = runBlocking { app.playlistStore.deviceId() }
        val lineup = runBlocking { app.playlistStore.lineup(session.id) }
        val deviceList = fetchMergedDevices(app, saved, deviceId, lineup)
        writeJson(
            socket,
            200,
            mapOf(
                "ok" to true,
                "email" to saved,
                "devices" to deviceList
            )
        )
    }

    private fun deleteDevice(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        val email = text(body, "email").trim().lowercase()
        val targetDeviceId = text(body, "targetDeviceId").trim()
        val session = session(app)
        val saved = session?.email?.trim()?.lowercase().orEmpty()
        if (session == null || saved.isBlank() || email != saved || targetDeviceId.isBlank()) {
            writeJson(socket, 400, mapOf("error" to "Invalid email or targetDeviceId"))
            return
        }
        val localDeviceId = runBlocking { app.playlistStore.deviceId() }
        if (targetDeviceId == localDeviceId) {
            writeJson(socket, 400, mapOf("error" to "Cannot delete the currently active TV from itself"))
            return
        }
        val cloudBase = com.olympus.iptv.BuildConfig.PORTAL_CLOUD_URL.trim().trimEnd('/')
        if (!cloudBase.startsWith("http")) {
            writeJson(socket, 400, mapOf("error" to "Cloud sync URL is not configured"))
            return
        }
        val ok = runCatching {
            val token = com.olympus.iptv.playlist.LineupClient(app).ensureDeviceToken(saved, localDeviceId)
            val quickHttp = com.olympus.iptv.playlist.HttpClients.shared.newBuilder()
                .connectTimeout(4000, java.util.concurrent.TimeUnit.MILLISECONDS)
                .readTimeout(6000, java.util.concurrent.TimeUnit.MILLISECONDS)
                .build()
            val reqBody = gson.toJson(mapOf("email" to saved, "deviceId" to localDeviceId, "targetDeviceId" to targetDeviceId))
                .toRequestBody("application/json; charset=utf-8".toMediaType())
            val apiKey = com.olympus.iptv.BuildConfig.PORTAL_API_KEY.trim()
            val reqBuilder = Request.Builder()
                .url("$cloudBase/api/devices/delete")
                .header("X-Device-Id", localDeviceId)
                .post(reqBody)
            if (!token.isNullOrBlank()) reqBuilder.header("X-Device-Token", token)
            if (apiKey.isNotEmpty()) reqBuilder.header("X-Olympus-Api-Key", apiKey)
            quickHttp.newCall(reqBuilder.build()).execute().use { it.isSuccessful }
        }.getOrDefault(false)
        if (!ok) {
            writeJson(socket, 502, mapOf("error" to "Could not delete device from cloud server"))
            return
        }
        writeJson(socket, 200, mapOf("ok" to true, "deleted" to targetDeviceId))
    }

    private fun cloneDevice(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        val email = text(body, "email").trim().lowercase()
        val sourceDeviceId = text(body, "sourceDeviceId").trim()
        val singleTarget = text(body, "targetDeviceId").trim()
        val multiTargets = body.getAsJsonArray("targetDeviceIds")?.mapNotNull {
            it.takeUnless { el -> el.isJsonNull }?.asString?.trim()?.takeIf { s -> s.isNotEmpty() }
        }.orEmpty()
        val targets = (if (multiTargets.isNotEmpty()) multiTargets else listOfNotNull(singleTarget.takeIf { it.isNotEmpty() })).distinct()
        val session = session(app)
        val saved = session?.email?.trim()?.lowercase().orEmpty()
        if (session == null || email.isEmpty() || saved.isEmpty() || email != saved) {
            writeJson(socket, 401, mapOf("error" to "Account mismatch"))
            return
        }
        if (sourceDeviceId.isEmpty() || targets.isEmpty()) {
            writeJson(socket, 400, mapOf("error" to "Select at least one target device"))
            return
        }
        val cloudBase = com.olympus.iptv.BuildConfig.PORTAL_CLOUD_URL.trim().trimEnd('/')
        if (!cloudBase.startsWith("http")) {
            writeJson(socket, 400, mapOf("error" to "Cloud sync URL is not configured"))
            return
        }
        val localDeviceId = runBlocking { app.playlistStore.deviceId() }
        val respJson = runCatching {
            val token = com.olympus.iptv.playlist.LineupClient(app).ensureDeviceToken(saved, localDeviceId)
            val quickHttp = com.olympus.iptv.playlist.HttpClients.shared.newBuilder()
                .connectTimeout(5000, java.util.concurrent.TimeUnit.MILLISECONDS)
                .readTimeout(10000, java.util.concurrent.TimeUnit.MILLISECONDS)
                .build()
            val payload = JsonObject().apply {
                addProperty("email", saved)
                addProperty("sourceDeviceId", sourceDeviceId)
                add("targetDeviceIds", gson.toJsonTree(targets))
                if (body.has("lineup") && body.get("lineup").isJsonObject) {
                    add("lineup", body.getAsJsonObject("lineup"))
                }
            }
            val reqBody = gson.toJson(payload).toRequestBody("application/json; charset=utf-8".toMediaType())
            val apiKey = com.olympus.iptv.BuildConfig.PORTAL_API_KEY.trim()
            val reqBuilder = Request.Builder()
                .url("$cloudBase/api/devices/clone")
                .header("X-Device-Id", localDeviceId)
                .post(reqBody)
            if (!token.isNullOrBlank()) reqBuilder.header("X-Device-Token", token)
            if (apiKey.isNotEmpty()) reqBuilder.header("X-Olympus-Api-Key", apiKey)
            quickHttp.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) null
                else com.google.gson.JsonParser.parseString(resp.body.string().orEmpty()).asJsonObject
            }
        }.getOrNull()
        if (respJson == null) {
            writeJson(socket, 502, mapOf("error" to "Could not copy config via cloud server"))
            return
        }
        if (targets.any { it.equals(localDeviceId, ignoreCase = true) }) {
            val incoming = respJson.getAsJsonObject("lineup")?.let {
                runCatching { gson.fromJson(it, LineupConfig::class.java) }.getOrNull()
            }
            if (incoming != null) {
                runBlocking {
                    val local = app.playlistStore.lineup(session.id)
                    val safe = com.olympus.iptv.playlist.AdultGroup.preserveLocalParentalOverrides(local, incoming)
                    app.playlistStore.saveLineup(session.id, safe)
                    respJson.add("lineup", gson.toJsonTree(safe))
                }
            }
        }
        writeJson(socket, 200, respJson)
    }

    private fun login(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        val gate = gate(app, text(body, "email"), text(body, "deviceId"))
        if (gate == null) {
            writeJson(socket, 401, mapOf("error" to "That device is not registered yet. Open Olympus-IPTV on the TV once with this email."))
            return
        }
        val playlistId = gate.playlist.id
        clearGuideCache()
        val email = gate.playlist.email?.trim()?.lowercase().orEmpty()
        val page = runBlocking { app.playlistStore.savedPage(playlistId) }
        val localDeviceId = runBlocking { app.playlistStore.deviceId() }
        val deviceList = fetchMergedDevices(app, email, localDeviceId, page.favorites.lineup)
        if (gate.isRemote) {
            val client = com.olympus.iptv.playlist.LineupClient(app)
            val remoteLineup = runCatching { client.remoteLineup(email, gate.deviceId) }.getOrNull() ?: LineupConfig()
            val remoteFavs = runCatching { client.pullFavorites(email, gate.deviceId) }.getOrNull()
            val favState = com.olympus.iptv.data.FavoritePage(
                ids = remoteFavs?.first.orEmpty(),
                revision = remoteFavs?.second ?: 0L,
                lineup = remoteLineup
            )
            writeJson(
                socket,
                200,
                mapOf(
                    "ok" to true,
                    "email" to email,
                    "deviceId" to gate.deviceId,
                    "remote" to true,
                    "devices" to deviceList,
                    "catalog" to catalog(app, playlistId),
                    "lineup" to filled(remoteLineup),
                    "refreshedAt" to page.refreshedAt,
                    "favorites" to publicFavorites(app, playlistId, favState),
                    "recordings" to page.recordings
                )
            )
            return
        }
        val stamp = app.catalogDb.libraryStamp(playlistId)
        val etag = "$stamp-${page.favorites.lineup.revision ?: 0L}-${page.favorites.revision}-${page.refreshedAt}"
        if (notModified(etag)) {
            writeNotModified(socket, etag)
            return
        }
        writeJson(
            socket,
            200,
            mapOf(
                "ok" to true,
                "email" to email,
                "deviceId" to gate.deviceId,
                "devices" to deviceList,
                "catalog" to catalog(app, playlistId),
                "lineup" to filled(page.favorites.lineup),
                "refreshedAt" to page.refreshedAt,
                "favorites" to publicFavorites(app, playlistId, page.favorites),
                "recordings" to page.recordings
            ),
            etag
        )
    }

    private fun remoteFavorites(app: OlympusIptvApp, socket: Socket) {
        val playlist = runBlocking { app.playlistStore.playlists.first().firstOrNull() }
        if (playlist == null) {
            writeJson(socket, 404, mapOf("error" to "No playlist"))
            return
        }
        val ids = runBlocking { app.playlistStore.favorites(playlist.id) }
        val bareIds = ids.map { it.substringAfter(':') }.distinct()
        val liveById = app.catalogDb.readChannelsByIds(playlist.id, CatalogDb.LIVE, bareIds).associateBy { it.id }
        val vodById = if (liveById.size < bareIds.size) {
            app.catalogDb.readChannelsByIds(playlist.id, CatalogDb.VOD, bareIds.filter { it !in liveById }).associateBy { it.id }
        } else {
            emptyMap()
        }
        val rows = ids.map { id ->
            val bare = id.substringAfter(':')
            val channel = liveById[bare] ?: vodById[bare]
            mapOf("id" to id, "name" to (channel?.name ?: bare))
        }
        writeJson(socket, 200, mapOf("favorites" to rows))
    }

    private fun saveRemoteFavorites(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        val playlist = runBlocking { app.playlistStore.playlists.first().firstOrNull() }
        if (playlist == null) {
            writeJson(socket, 404, mapOf("error" to "No playlist"))
            return
        }
        val ids = body.getAsJsonArray("ids")?.map { it.asString }?.filter { it.isNotBlank() }.orEmpty()
        runBlocking { app.playlistStore.saveFavorites(playlist.id, ids, System.currentTimeMillis()) }
        writeJson(socket, 200, mapOf("ok" to true))
    }

    private fun favorites(app: OlympusIptvApp, socket: Socket, email: String?, deviceId: String?) {
        val gate = gate(app, email, deviceId) ?: run {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val revision = runBlocking { app.playlistStore.favoritesRevision(gate.playlist.id) }
        val etag = "fav-${gate.playlist.id}-$revision"
        if (notModified(etag)) {
            writeNotModified(socket, etag)
            return
        }
        writeJson(socket, 200, publicFavorites(app, gate.playlist.id), etag)
    }

    private fun saveFavorites(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        val gate = gate(app, text(body, "email"), text(body, "deviceId")) ?: run {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val playlistId = gate.playlist.id
        if (gate.isRemote) {
            val email = gate.playlist.email?.trim().orEmpty()
            val client = com.olympus.iptv.playlist.LineupClient(app)
            val remote = runCatching { client.pullFavorites(email, gate.deviceId) }.getOrNull()
            val currentIds = remote?.first.orEmpty().toMutableList()
            val baseRev = remote?.second ?: 0L
            val add = text(body, "add")
            val remove = text(body, "remove")
            var ids = currentIds.toMutableList()
            if (add.isNotBlank()) {
                if (!ids.contains(add)) ids.add(add)
            } else if (remove.isNotBlank()) {
                ids.remove(remove)
            } else if (body.has("order") && body.get("order").isJsonArray) {
                val posted = ArrayList<String>()
                for (item in body.getAsJsonArray("order")) {
                    val id = item.asString.trim()
                    if (id.isNotBlank() && id !in posted && id in ids) posted.add(id)
                }
                ids = (posted + ids.filter { it !in posted }).toMutableList()
            } else if (body.has("ids") && body.get("ids").isJsonArray) {
                ids = body.getAsJsonArray("ids").map { it.asString.trim() }.filter { it.isNotBlank() }.toMutableList()
            }
            val rev = maxOf(System.currentTimeMillis(), baseRev + 1L)
            runCatching { client.pushFavorites(email, gate.deviceId, ids, rev, baseRev) }.let { }
            val favState = com.olympus.iptv.data.FavoritePage(ids = ids, revision = rev, lineup = LineupConfig())
            writeJson(socket, 200, mapOf("ok" to true, "favorites" to publicFavorites(app, playlistId, favState)))
            return
        }
        val current = runBlocking { app.playlistStore.favorites(playlistId) }.toMutableList()
        val dropped = removed.getOrPut(playlistId) { mutableListOf() }
        val add = text(body, "add")
        val remove = text(body, "remove")
        var ids = current.toMutableList()
        if (add.isNotBlank()) {
            dropped.remove(add)
            if (!ids.contains(add)) ids.add(add)
        } else if (remove.isNotBlank()) {
            ids.remove(remove)
            if (!dropped.contains(remove)) dropped.add(remove)
        } else if (body.has("order") && body.get("order").isJsonArray) {
            val posted = ArrayList<String>()
            for (item in body.getAsJsonArray("order")) {
                val id = item.asString.trim()
                if (id.isNotBlank() && id !in posted && id in ids) posted.add(id)
            }
            ids = (posted + ids.filter { it !in posted }).toMutableList()
        } else if (body.has("ids") && body.get("ids").isJsonArray) {
            val incoming = body.getAsJsonArray("ids").map { it.asString.trim() }.filter { it.isNotBlank() }
            val base = body.get("baseRevision")?.asLong ?: 0L
            val serverRevision = runBlocking { app.playlistStore.favoritesRevision(playlistId) }
            ids = if (base < serverRevision) {
                val merged = incoming.filter { it !in dropped }.toMutableList()
                for (id in current) if (id !in merged) merged.add(id)
                merged
            } else {
                dropped.removeAll { it in incoming }
                incoming.toMutableList()
            }
        }
        if (ids != current) {
            runBlocking { app.playlistStore.saveFavorites(playlistId, ids, System.currentTimeMillis()) }
        }
        writeJson(socket, 200, mapOf("ok" to true, "favorites" to publicFavorites(app, playlistId)))
    }

    private fun autoFavorites(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        val gate = gate(app, text(body, "email"), text(body, "deviceId")) ?: run {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val playlistId = gate.playlist.id
        val channels = guide(app, playlistId)
        val mode = text(body, "mode")
        if (mode == "teams") {
            val teams = AutoFavorites.teamsFor(text(body, "sport"), channels).map { it.name }
            writeJson(socket, 200, mapOf("ok" to true, "teams" to teams))
            return
        }
        val incomingZip = com.olympus.iptv.data.ZipLocator.normalizeZip(text(body, "zip"))
        var resolvedLat = gate.playlist.homeLat
        var resolvedLon = gate.playlist.homeLon
        var resolvedZip = gate.playlist.homeZip.orEmpty()
        val zipToResolve = when {
            incomingZip.length == 5 -> incomingZip
            (resolvedLat == null || resolvedLon == null) && resolvedZip.length == 5 -> resolvedZip
            else -> ""
        }
        if (zipToResolve.length == 5) {
            val z = com.olympus.iptv.data.ZipLocator.resolve(zipToResolve)
            if (z != null) {
                resolvedLat = z.lat
                resolvedLon = z.lon
                resolvedZip = z.zip
                if (gate.playlist.homeZip != z.zip || gate.playlist.homeLat != z.lat || gate.playlist.homeLon != z.lon) {
                    runBlocking {
                        app.playlistStore.saveSession(
                            gate.playlist.copy(
                                homeZip = z.zip,
                                homeLat = z.lat,
                                homeLon = z.lon,
                                homeCountry = z.country
                            )
                        )
                    }
                }
            }
        }
        val place = resolvedLat to resolvedLon
        val picks: List<AutoFavorites.ChannelPick>
        var market = ""
        when (mode) {
            "local" -> {
                val result = if (place.first != null && place.second != null) {
                    AutoFavorites.localPicks(channels, place.first!!, place.second!!)
                } else {
                    AutoFavorites.LocalResult("", AutoFavorites.nationalPicks(channels))
                }
                market = result.market
                picks = result.picks
            }
            "sports" -> picks = AutoFavorites.sportsPicks(channels)
            "filo", "utoob", "fubo", "directv", "frndly", "hulu" -> {
                val result = AutoFavorites.packagePicks(mode, channels, place.first, place.second)
                market = result.market
                picks = result.picks
            }
            "sling-orange", "sling-blue" -> {
                val result = AutoFavorites.slingPicks(mode == "sling-orange", channels, place.first, place.second)
                market = result.market
                picks = result.picks
            }
            "add-teams" -> {
                val names = if (body.has("teams") && body.get("teams").isJsonArray) {
                    body.getAsJsonArray("teams").map { it.asString }
                } else {
                    emptyList()
                }
                picks = AutoFavorites.picksForTeams(text(body, "sport"), channels, names)
            }
            else -> {
                writeJson(socket, 400, mapOf("error" to "Unknown favorites request"))
                return
            }
        }
        val counts = applyPicks(app, playlistId, picks)
        app.notifyLineupChanged(playlistId)
        val favorites = runBlocking { app.playlistStore.favoritePage(playlistId) }
        writeJson(
            socket,
            200,
            mapOf(
                "ok" to true,
                "market" to market,
                "zip" to resolvedZip,
                "city" to "",
                "added" to counts.first,
                "already" to counts.second,
                "favorites" to publicFavorites(app, playlistId, favorites),
                "lineup" to filled(favorites.lineup)
            )
        )
    }

    private fun applyPicks(app: OlympusIptvApp, playlistId: String, picks: List<AutoFavorites.ChannelPick>): Pair<Int, Int> {
        val ids = runBlocking { app.playlistStore.favorites(playlistId) }.toMutableList()
        val dropped = removed.getOrPut(playlistId) { mutableListOf() }
        val lineup = runBlocking { app.playlistStore.lineup(playlistId) }
        val names = lineup.channelNames.orEmpty().toMutableMap()
        var added = 0
        var already = 0
        var labeled = false
        for (pick in picks) {
            val key = "live:${pick.id}"
            if (key in ids) already += 1
            else {
                ids.add(key)
                added += 1
            }
            dropped.remove(key)
            if (pick.label.isNotBlank()) {
                names[pick.id] = pick.label
                labeled = true
            }
        }
        val revision = System.currentTimeMillis()
        runBlocking {
            app.playlistStore.saveFavorites(playlistId, ids, revision)
            if (labeled) app.playlistStore.saveLineup(playlistId, filled(lineup).copy(channelNames = names, revision = revision))
        }
        return added to already
    }

    private fun search(app: OlympusIptvApp, socket: Socket, query: Map<String, String>) {
        val gate = gate(app, query["email"], query["deviceId"]) ?: run {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val text = query["q"].orEmpty().trim()
        val limit = (query["limit"]?.toIntOrNull() ?: 40).coerceIn(1, 80)
        val kind = query["kind"].orEmpty().uppercase(Locale.US)
        val buckets = when (kind) {
            "VOD" -> listOf(CatalogDb.VOD)
            "SERIES" -> listOf(CatalogDb.SERIES)
            "LIVE" -> listOf(CatalogDb.LIVE)
            else -> listOf(CatalogDb.LIVE, CatalogDb.VOD, CatalogDb.SERIES)
        }
        val rows = ArrayList<Map<String, String>>()
        for (bucket in buckets) {
            if (rows.size >= limit) break
            val found = app.catalogDb.searchChannels(gate.playlist.id, bucket, text, limit - rows.size)
            val kindLabel = when (bucket) {
                CatalogDb.VOD -> "VOD"
                CatalogDb.SERIES -> "SERIES"
                else -> "LIVE"
            }
            for (channel in found) {
                val slim = mapOf(
                    "id" to channel.id,
                    "name" to channel.name,
                    "groupId" to (channel.categoryId ?: channel.groupTitle.orEmpty()),
                    "kind" to kindLabel,
                    "logo" to channel.logoUrl.orEmpty()
                )
                rememberLogo(channel.logoUrl)
                rows.add(slim)
            }
        }
        writeJson(socket, 200, mapOf("channels" to rows))
    }

    private val groupPageCacheLock = Any()
    private val groupPageCache = object : LinkedHashMap<String, Map<String, Any>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, Any>>?) = size > 20
    }

    private fun group(app: OlympusIptvApp, socket: Socket, query: Map<String, String>) {
        val gate = gate(app, query["email"], query["deviceId"]) ?: run {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val groupId = query["groupId"].orEmpty()
        val groupName = query["groupName"].orEmpty()
        val needle = query["q"].orEmpty().trim().lowercase(Locale.US)
        val limit = (query["limit"]?.toIntOrNull() ?: 400).coerceIn(1, 400)
        val lineup = runBlocking { app.playlistStore.lineup(gate.playlist.id) }
        val savedPin = lineup.groupPins.orEmpty()[groupId]
        if (!savedPin.isNullOrBlank()) {
            val given = query["pin"].orEmpty()
            if (!GroupLock.accepts(lineup, groupId, given)) {
                writeJson(socket, 403, mapOf("error" to "Incorrect password"))
                return
            }
        }
        val cacheKey = "${gate.playlist.id}|$groupId|$needle|$limit|${lineup.revision ?: 0L}"
        synchronized(groupPageCacheLock) { groupPageCache[cacheKey] }?.let { cached ->
            writeJson(socket, 200, cached)
            return
        }
        val order = lineup.channelOrder.orEmpty()[groupId].orEmpty()
        val page: List<CatalogDb.SlimChannel>
        val total: Int
        if (order.isEmpty()) {
            page = app.catalogDb.slimInGroup(gate.playlist.id, groupId, needle, limit, byName = true, groupName = groupName)
            total = if (page.size < limit) page.size else app.catalogDb.countInGroup(gate.playlist.id, groupId, needle, groupName = groupName)
        } else {
            val rank = HashMap<String, Int>(order.size)
            order.forEachIndexed { index, id -> rank[id] = index }
            val fetchCap = (limit * 8).coerceIn(limit, 800)
            val matches = app.catalogDb.slimInGroup(
                gate.playlist.id,
                groupId,
                needle,
                limit = fetchCap,
                groupName = groupName
            )
            page = matches.sortedWith(compareBy({ rank[it.id] ?: 999999 }, { it.name.lowercase(Locale.US) })).take(limit)
            total = if (matches.size < fetchCap) matches.size else app.catalogDb.countInGroup(gate.playlist.id, groupId, needle, groupName = groupName)
        }
        val pageRows = page.map { channel ->
            rememberLogo(channel.logo)
            mapOf(
                "id" to channel.id,
                "name" to channel.name,
                "groupId" to channel.groupId,
                "kind" to channel.kind,
                "logo" to channel.logo
            )
        }
        val payload = mapOf("channels" to pageRows, "total" to total)
        synchronized(groupPageCacheLock) { groupPageCache[cacheKey] = payload }
        writeJson(socket, 200, payload)
    }

    private fun profile(app: OlympusIptvApp, socket: Socket, email: String?, deviceId: String?) {
        val gate = gate(app, email, deviceId) ?: run {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val lineup = filled(runBlocking { app.playlistStore.lineup(gate.playlist.id) })
        val favorites = runBlocking { app.playlistStore.favorites(gate.playlist.id) }
        writeJson(
            socket,
            200,
            mapOf(
                "olympus-iptv" to "profile",
                "deviceId" to gate.deviceId,
                "exportedAt" to System.currentTimeMillis().toString(),
                "lineup" to lineup,
                "favorites" to favorites,
                "avSync" to com.olympus.iptv.data.AvSyncStore.all(app)
            )
        )
    }

    private fun restoreProfile(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        val gate = gate(app, text(body, "email"), text(body, "deviceId")) ?: run {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val incoming = body.get("lineup")?.let { gson.fromJson(it, LineupConfig::class.java) }
        if (incoming != null) {
            val next = filled(incoming).let { config ->
                if ((config.revision ?: 0L) == 0L) config.copy(revision = System.currentTimeMillis()) else config
            }
            runBlocking { app.playlistStore.saveLineup(gate.playlist.id, next) }
        }
        if (body.has("favorites") && body.get("favorites").isJsonArray) {
            val ids = body.getAsJsonArray("favorites").map { it.asString.trim() }.filter { it.isNotBlank() }
            runBlocking { app.playlistStore.saveFavorites(gate.playlist.id, ids, System.currentTimeMillis()) }
        }
        if (body.has("avSync") && body.get("avSync").isJsonObject) {
            val offsets = LinkedHashMap<String, Int>()
            for ((key, value) in body.getAsJsonObject("avSync").entrySet()) {
                if (value.isJsonPrimitive && value.asJsonPrimitive.isNumber) offsets[key] = value.asInt
            }
            com.olympus.iptv.data.AvSyncStore.replace(app, offsets)
        }
        writeJson(socket, 200, mapOf("ok" to true))
    }

    private fun lineup(app: OlympusIptvApp, socket: Socket, email: String?, deviceId: String?) {
        val gate = gate(app, email, deviceId) ?: run {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val config = filled(runBlocking { app.playlistStore.lineup(gate.playlist.id) })
        val etag = "line-${gate.playlist.id}-${config.revision ?: 0L}"
        if (notModified(etag)) {
            writeNotModified(socket, etag)
            return
        }
        writeJson(socket, 200, mapOf("lineup" to config), etag)
    }

    private fun saveLineup(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        val gate = gate(app, text(body, "email"), text(body, "deviceId")) ?: run {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val incoming = body.get("lineup")?.let { gson.fromJson(it, LineupConfig::class.java) } ?: LineupConfig()
        val base = body.get("baseRevision")?.asLong ?: 0L
        if (gate.isRemote) {
            val email = gate.playlist.email?.trim().orEmpty()
            val next = filled(incoming).copy(revision = maxOf(incoming.revision ?: 0L, System.currentTimeMillis(), base + 1L))
            val pushed = runCatching {
                com.olympus.iptv.playlist.LineupClient(app).push(email, gate.deviceId, next, base)
            }.getOrDefault(next)
            writeJson(socket, 200, mapOf("ok" to true, "lineup" to filled(pushed)))
            return
        }
        val current = filled(runBlocking { app.playlistStore.lineup(gate.playlist.id) })
        if (base > 0L && (current.revision ?: 0L) > base) {
            writeJson(socket, 200, mapOf("ok" to true, "lineup" to current, "kept" to true))
            return
        }
        val baseRev = current.revision ?: 0L
        val next = filled(incoming).let { config ->
            val bumped = maxOf(config.revision ?: 0L, System.currentTimeMillis(), baseRev + 1L)
            config.copy(revision = bumped)
        }
        if (gson.toJson(next.copy(revision = baseRev)) != gson.toJson(current)) {
            runBlocking { app.playlistStore.saveLineup(gate.playlist.id, next) }
            val email = gate.playlist.email?.trim().orEmpty()
            if (email.isNotBlank()) {
                app.appScope.launch {
                    val deviceId = runCatching { app.playlistStore.deviceId() }.getOrDefault("")
                    if (deviceId.isNotBlank()) {
                        runCatching { com.olympus.iptv.playlist.LineupClient(app).push(email, deviceId, next, baseRev) }.let { }
                    }
                }
            }
        }
        writeJson(socket, 200, mapOf("ok" to true, "lineup" to next))
    }

    private fun renameGroups(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        val gate = gate(app, text(body, "email"), text(body, "deviceId")) ?: run {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val batchFinds = body.get("finds")?.takeIf { it.isJsonArray }?.asJsonArray
            ?.mapNotNull { it.takeIf { el -> el.isJsonPrimitive }?.asString?.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        val finds = if (batchFinds.isNotEmpty()) batchFinds else listOf(text(body, "find")).filter { it.isNotBlank() }
        if (finds.isEmpty()) {
            writeJson(socket, 400, mapOf("error" to "Type the text to find first."))
            return
        }
        val replacement = if (body.has("replace") && body.get("replace").isJsonPrimitive) {
            body.get("replace").asString
        } else {
            ""
        }
        val result = app.catalogDb.replaceGroupLabelsBatch(gate.playlist.id, finds, replacement)
        clearGuideCache()
        val lineup = filled(runBlocking { app.playlistStore.lineup(gate.playlist.id) })
        val names = lineup.groupNames.orEmpty().mapNotNull { (id, name) ->
            var next = name
            for (needle in finds) {
                next = com.olympus.iptv.data.GroupRename.replaceAll(next, needle, replacement).trim()
            }
            if (next.isEmpty()) null else id to next
        }.toMap()
        val next = lineup.copy(groupNames = names, revision = System.currentTimeMillis())
        runBlocking { app.playlistStore.saveLineup(gate.playlist.id, next) }
        app.notifyLineupChanged(gate.playlist.id)
        writeJson(
            socket,
            200,
            mapOf(
                "ok" to true,
                "changed" to result.first,
                "examples" to result.second.map { mapOf("before" to it.before, "after" to it.after) },
                "lineup" to next
            )
        )
    }

    private fun sanitizeChannels(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        forwardSanitize(app, socket, body, "/api/sanitize/channels", applyLocalGroups = false)
    }

    private fun sanitizeGroups(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        forwardSanitize(app, socket, body, "/api/sanitize/groups", applyLocalGroups = true)
    }

    private fun sanitize(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        forwardSanitize(app, socket, body, "/api/sanitize", applyLocalGroups = true)
    }

    private fun forwardSanitize(
        app: OlympusIptvApp,
        socket: Socket,
        body: JsonObject,
        endpoint: String,
        applyLocalGroups: Boolean
    ) {
        val gate = gate(app, text(body, "email"), text(body, "deviceId")) ?: run {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val cloudBase = com.olympus.iptv.BuildConfig.PORTAL_CLOUD_URL.trim().trimEnd('/')
        if (!cloudBase.startsWith("http")) {
            writeJson(socket, 503, mapOf("error" to "Cloud API URL is not configured"))
            return
        }
        val email = text(body, "email").ifBlank { gate.playlist.email.orEmpty() }
        val deviceId = text(body, "deviceId").ifBlank { runBlocking { app.playlistStore.deviceId() } }
        val groupTokens = ArrayList<String>()
        body.getAsJsonArray("groupStrip")?.forEach { el ->
            if (el.isJsonPrimitive) {
                val t = el.asString.trim()
                if (t.isNotEmpty()) groupTokens.add(t)
            }
        }
        val payload = JsonObject().apply {
            addProperty("email", email)
            addProperty("deviceId", deviceId)
            body.get("channelStrip")?.let { add("channelStrip", it) }
            body.get("channelKept")?.let { add("channelKept", it) }
            body.get("groupStrip")?.let { add("groupStrip", it) }
        }
        val resp: Pair<Int, String> = runCatching {
            val reqBody = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
            val token = com.olympus.iptv.playlist.LineupClient(app).ensureDeviceToken(email, deviceId)
            val apiKey = com.olympus.iptv.BuildConfig.PORTAL_API_KEY.trim()
            val builder = Request.Builder()
                .url("$cloudBase$endpoint")
                .post(reqBody)
                .header("X-Device-Id", deviceId)
            if (!token.isNullOrBlank()) builder.header("X-Device-Token", token)
            if (apiKey.isNotEmpty()) builder.header("X-Olympus-Api-Key", apiKey)
            val client = com.olympus.iptv.playlist.HttpClients.shared.newBuilder()
                .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                .build()
            client.newCall(builder.build()).execute().use { r ->
                r.code to (r.body.string().orEmpty())
            }
        }.getOrElse { err ->
            writeJson(socket, 502, mapOf("error" to (err.message ?: "Cloud API unreachable")))
            return
        }
        val parsed = runCatching { JsonParser.parseString(resp.second).asJsonObject }.getOrNull()
        if (resp.first !in 200..299 || parsed == null) {
            val msg = parsed?.get("error")?.takeIf { it.isJsonPrimitive }?.asString
                ?: if (resp.first == 502 || resp.first == 404) {
                    "Cloud API returned ${resp.first} — make sure the latest nodeapi is deployed & running."
                } else {
                    "Cloud sanitize failed (${resp.first})"
                }
            writeJson(socket, if (resp.first in 400..599) resp.first else 502, mapOf("error" to msg))
            return
        }
        var localGroupsChanged = 0
        if (applyLocalGroups && groupTokens.isNotEmpty()) {
            localGroupsChanged = runCatching {
                app.catalogDb.sanitizeGroupNames(gate.playlist.id, groupTokens)
            }.getOrDefault(0)
        }
        parsed.get("lineup")?.takeIf { it.isJsonObject }?.let { lineupObj ->
            runCatching {
                val next = gson.fromJson(lineupObj, LineupConfig::class.java)
                if (next != null) {
                    runBlocking { app.playlistStore.saveLineup(gate.playlist.id, next) }
                }
            }.let { }
        }
        if (localGroupsChanged > 0 && (parsed.get("groupsChanged")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0) == 0) {
            parsed.addProperty("groupsChanged", localGroupsChanged)
        }
        clearGuideCache()
        app.notifyLineupChanged(gate.playlist.id)
        writeBytes(socket, 200, "application/json; charset=utf-8", parsed.toString().toByteArray(), "no-store")
    }

    private fun parseGuideNames(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        val gate = gate(app, text(body, "email"), text(body, "deviceId")) ?: run {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val enabled = flag(body, "enabled", true)
        val cloudBase = com.olympus.iptv.BuildConfig.PORTAL_CLOUD_URL.trim().trimEnd('/')
        if (!cloudBase.startsWith("http")) {
            writeJson(socket, 503, mapOf("error" to "Cloud API URL is not configured"))
            return
        }
        val email = text(body, "email").ifBlank { gate.playlist.email.orEmpty() }
        val deviceId = text(body, "deviceId").ifBlank { runBlocking { app.playlistStore.deviceId() } }
        val payload = JsonObject().apply {
            addProperty("email", email)
            addProperty("deviceId", deviceId)
            addProperty("enabled", enabled)
        }
        val resp: Pair<Int, String> = runCatching {
            val reqBody = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
            val token = com.olympus.iptv.playlist.LineupClient(app).ensureDeviceToken(email, deviceId)
            val apiKey = com.olympus.iptv.BuildConfig.PORTAL_API_KEY.trim()
            val builder = Request.Builder()
                .url("$cloudBase/api/epg/parse")
                .post(reqBody)
                .header("X-Device-Id", deviceId)
            if (!token.isNullOrBlank()) builder.header("X-Device-Token", token)
            if (apiKey.isNotEmpty()) builder.header("X-Olympus-Api-Key", apiKey)
            com.olympus.iptv.playlist.HttpClients.shared.newCall(builder.build()).execute().use { r ->
                r.code to (r.body.string().orEmpty())
            }
        }.getOrElse { err ->
            writeJson(socket, 502, mapOf("error" to (err.message ?: "Cloud API unreachable")))
            return
        }
        val parsed = runCatching { JsonParser.parseString(resp.second).asJsonObject }.getOrNull()
        if (resp.first !in 200..299 || parsed == null) {
            val msg = parsed?.get("error")?.takeIf { it.isJsonPrimitive }?.asString
                ?: "Cloud EPG parse failed (${resp.first}) — make sure the latest nodeapi is deployed."
            writeJson(socket, if (resp.first in 400..599) resp.first else 502, mapOf("error" to msg))
            return
        }
        parsed.get("lineup")?.takeIf { it.isJsonObject }?.let { lineupObj ->
            runCatching {
                val next = gson.fromJson(lineupObj, LineupConfig::class.java)
                if (next != null) {
                    runBlocking { app.playlistStore.saveLineup(gate.playlist.id, next) }
                }
            }.let { }
        }
        clearGuideCache()
        app.notifyLineupChanged(gate.playlist.id)
        writeBytes(socket, 200, "application/json; charset=utf-8", resp.second.toByteArray(), "no-store")
    }

    private fun strip(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        val gate = gate(app, text(body, "email"), text(body, "deviceId")) ?: run {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val result = app.catalogDb.stripImageNames(gate.playlist.id)
        clearGuideCache()
        val lineup = filled(runBlocking { app.playlistStore.lineup(gate.playlist.id) })
        val groups = lineup.groupNames.orEmpty().mapValues { NameImages.strip(it.value) }
        val channels = lineup.channelNames.orEmpty().mapValues { NameImages.strip(it.value) }
        val next = lineup.copy(groupNames = groups, channelNames = channels, revision = System.currentTimeMillis())
        runBlocking { app.playlistStore.saveLineup(gate.playlist.id, next) }
        writeJson(
            socket,
            200,
            mapOf(
                "ok" to true,
                "changed" to result.first,
                "examples" to result.second.map { mapOf("before" to it.before, "after" to it.after) },
                "lineup" to next
            )
        )
    }

    private fun recordings(app: OlympusIptvApp, socket: Socket, email: String?, deviceId: String?) {
        val gate = gate(app, email, deviceId) ?: run {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        writeJson(socket, 200, runBlocking { app.playlistStore.recordingBook(gate.playlist.id) })
    }

    private fun saveRecordings(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        val gate = gate(app, text(body, "email"), text(body, "deviceId")) ?: run {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val previous = runBlocking { app.playlistStore.recordingBook(gate.playlist.id) }
        val incoming = body.get("recordings")?.let { gson.fromJson(it, RecordingBook::class.java) } ?: RecordingBook()
        val smb = incoming.smb ?: previous.smb
        val password = if (smb?.password.isNullOrBlank()) previous.smb?.password else smb.password
        val prevCloud = previous.cloudDriveOrEmpty()
        val inCloud = incoming.cloudDrive ?: prevCloud
        val providerChanged = !inCloud.provider.isNullOrBlank() &&
            !prevCloud.provider.isNullOrBlank() &&
            inCloud.normalizedProvider() != prevCloud.normalizedProvider()
        val mergedCloud = inCloud.copy(
            clientSecret = if (inCloud.clientSecret.isNullOrBlank() && !providerChanged) prevCloud.clientSecret else inCloud.clientSecret,
            refreshToken = if (inCloud.refreshToken.isNullOrBlank() && !providerChanged) prevCloud.refreshToken else inCloud.refreshToken,
            accountLabel = if (inCloud.accountLabel.isNullOrBlank() && !providerChanged) prevCloud.accountLabel else inCloud.accountLabel
        )
        val next = incoming.copy(
            smb = (smb ?: SmbSettings()).copy(password = password),
            cloudDrive = mergedCloud,
            revision = incoming.revision ?: System.currentTimeMillis()
        )
        if ((next.revision ?: 0L) >= previous.revisionOrZero()) {
            runBlocking { app.playlistStore.saveRecordingBook(gate.playlist.id, next) }
            val needsService = next.itemsOrEmpty().any {
                it.status == com.olympus.iptv.data.Recording.SCHEDULED ||
                    it.status == com.olympus.iptv.data.Recording.RECORDING
            } || next.seriesOrEmpty().isNotEmpty() || next.requestsOrEmpty().isNotEmpty()
            if (needsService) {
                runCatching { com.olympus.iptv.record.RecordingService.start(app) }.let { }
            }
        }
        val saved = runBlocking { app.playlistStore.recordingBook(gate.playlist.id) }
        writeJson(socket, 200, mapOf("ok" to true, "recordings" to saved))
    }

    private fun cloudAuthStart(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        val gate = gate(app, text(body, "email"), text(body, "deviceId")) ?: run {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val provider = text(body, "provider").trim().lowercase()
        val clientId = text(body, "clientId").trim()
        val clientSecret = text(body, "clientSecret").trim()
        val folder = text(body, "folder").trim().ifBlank { "Olympus-IPTV" }
        val deleteLocal = body.get("deleteLocalAfterUpload")?.takeIf { !it.isJsonNull }?.asBoolean ?: false
        val started = runCatching {
            com.olympus.iptv.record.CloudDriveUploader.startDeviceAuth(provider, clientId)
        }
        val auth = started.getOrElse { err ->
            writeJson(socket, 400, mapOf("error" to (err.message ?: "Could not start cloud sign-in")))
            return
        }
        val previous = runBlocking { app.playlistStore.recordingBook(gate.playlist.id) }
        val updated = previous.copy(
            cloudDrive = previous.cloudDriveOrEmpty().copy(
                provider = auth.provider,
                clientId = clientId.ifBlank { previous.cloudDriveOrEmpty().clientId },
                clientSecret = clientSecret.ifBlank { previous.cloudDriveOrEmpty().clientSecret },
                folder = folder,
                deleteLocalAfterUpload = deleteLocal
            ),
            revision = System.currentTimeMillis()
        )
        runBlocking { app.playlistStore.saveRecordingBook(gate.playlist.id, updated) }
        writeJson(
            socket,
            200,
            mapOf(
                "ok" to true,
                "provider" to auth.provider,
                "deviceCode" to auth.deviceCode,
                "userCode" to auth.userCode,
                "verificationUrl" to auth.verificationUrl,
                "expiresIn" to auth.expiresIn,
                "interval" to auth.interval
            )
        )
    }

    private fun cloudAuthPoll(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        val gate = gate(app, text(body, "email"), text(body, "deviceId")) ?: run {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val book = runBlocking { app.playlistStore.recordingBook(gate.playlist.id) }
        val cloud = book.cloudDriveOrEmpty()
        val provider = text(body, "provider").ifBlank { cloud.normalizedProvider() }
        val clientId = text(body, "clientId").ifBlank { cloud.clientId.orEmpty() }
        val clientSecret = text(body, "clientSecret").ifBlank { cloud.clientSecret.orEmpty() }
        val deviceCode = text(body, "deviceCode")
        when (val poll = com.olympus.iptv.record.CloudDriveUploader.pollDeviceAuth(provider, clientId, clientSecret, deviceCode)) {
            is com.olympus.iptv.record.CloudDriveUploader.DeviceAuthPoll.Pending -> {
                writeJson(socket, 200, mapOf("status" to "pending"))
            }
            is com.olympus.iptv.record.CloudDriveUploader.DeviceAuthPoll.Failed -> {
                writeJson(socket, 400, mapOf("status" to "error", "error" to poll.message))
            }
            is com.olympus.iptv.record.CloudDriveUploader.DeviceAuthPoll.Connected -> {
                val next = book.copy(
                    cloudDrive = cloud.copy(
                        provider = provider,
                        clientId = clientId.ifBlank { cloud.clientId },
                        clientSecret = clientSecret.ifBlank { cloud.clientSecret },
                        refreshToken = poll.refreshToken,
                        accountLabel = poll.accountLabel
                    ),
                    revision = System.currentTimeMillis()
                )
                runBlocking { app.playlistStore.saveRecordingBook(gate.playlist.id, next) }
                writeJson(
                    socket,
                    200,
                    mapOf(
                        "status" to "connected",
                        "accountLabel" to poll.accountLabel,
                        "recordings" to next
                    )
                )
            }
        }
    }

    private fun cloudDisconnect(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        val gate = gate(app, text(body, "email"), text(body, "deviceId")) ?: run {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val book = runBlocking { app.playlistStore.recordingBook(gate.playlist.id) }
        val next = book.copy(
            cloudDrive = book.cloudDriveOrEmpty().copy(
                refreshToken = "",
                accountLabel = ""
            ),
            revision = System.currentTimeMillis()
        )
        runBlocking { app.playlistStore.saveRecordingBook(gate.playlist.id, next) }
        writeJson(socket, 200, mapOf("ok" to true, "recordings" to next))
    }

    private fun cloudUploadExisting(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        val gate = gate(app, text(body, "email"), text(body, "deviceId")) ?: run {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val id = safePart(text(body, "id")) ?: run {
            writeJson(socket, 400, mapOf("error" to "Missing recording ID"))
            return
        }
        val book = runBlocking { app.playlistStore.recordingBook(gate.playlist.id) }
        val cloud = book.cloudDriveOrEmpty()
        if (!cloud.ready()) {
            writeJson(socket, 400, mapOf("error" to "Connect Google Drive or OneDrive first"))
            return
        }
        val item = book.itemsOrEmpty().firstOrNull { it.id == id } ?: run {
            writeJson(socket, 404, mapOf("error" to "Recording not found"))
            return
        }
        val fileName = item.fileName ?: run {
            writeJson(socket, 404, mapOf("error" to "Recording file missing"))
            return
        }
        val localFile = com.olympus.iptv.record.RecordingFiles.file(app, fileName)
        if (!localFile.exists() || localFile.length() <= 0L) {
            writeJson(socket, 404, mapOf("error" to "Local file not found on device"))
            return
        }
        val uploaded = runCatching {
            com.olympus.iptv.record.CloudDriveUploader.upload(cloud, localFile, fileName)
        }.getOrElse { err ->
            writeJson(socket, 500, mapOf("error" to (err.message ?: "Upload failed")))
            return
        }
        if (cloud.deleteLocalAfterUpload == true) {
            runCatching { localFile.delete() }.let { }
            com.olympus.iptv.record.RecordingFiles.invalidateSize()
        }
        val next = book.copy(
            items = book.itemsOrEmpty().map {
                if (it.id == id) it.copy(copied = true, cloudProvider = uploaded.provider, cloudUrl = uploaded.webUrl)
                else it
            },
            revision = System.currentTimeMillis()
        )
        runBlocking { app.playlistStore.saveRecordingBook(gate.playlist.id, next) }
        writeJson(socket, 200, mapOf("ok" to true, "cloudUrl" to uploaded.webUrl, "recordings" to next))
    }

    private fun proState(app: OlympusIptvApp, socket: Socket, email: String?, deviceId: String?) {
        if (gate(app, email, deviceId) == null) {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val state = com.olympus.iptv.data.ProFeatureStore.load(app)
        writeJson(
            socket,
            200,
            mapOf(
                "ok" to true,
                "pro" to state,
                "quadSupported" to !com.olympus.iptv.ui.DeviceForm.isLowRam(app),
                "downloadsBytes" to com.olympus.iptv.record.OfflineDownloadManager.usedBytes(app),
                "diagnostics" to com.olympus.iptv.ui.DeviceCompat.diagnostics(app)
            )
        )
    }

    private fun saveProState(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        if (gate(app, text(body, "email"), text(body, "deviceId")) == null) {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val incoming = body.get("pro")?.let {
            runCatching { gson.fromJson(it, com.olympus.iptv.data.ProState::class.java) }.getOrNull()
        } ?: com.olympus.iptv.data.ProFeatureStore.load(app)
        val existing = com.olympus.iptv.data.ProFeatureStore.load(app)
        val saved = com.olympus.iptv.data.ProFeatureStore.save(
            app,
            incoming.copy(downloads = existing.downloads)
        )
        writeJson(
            socket,
            200,
            mapOf(
                "ok" to true,
                "pro" to saved,
                "quadSupported" to !com.olympus.iptv.ui.DeviceForm.isLowRam(app)
            )
        )
    }

    private fun listDownloads(app: OlympusIptvApp, socket: Socket, email: String?, deviceId: String?) {
        if (gate(app, email, deviceId) == null) {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val state = com.olympus.iptv.data.ProFeatureStore.load(app)
        writeJson(
            socket,
            200,
            mapOf(
                "ok" to true,
                "downloads" to state.downloads,
                "usedBytes" to com.olympus.iptv.record.OfflineDownloadManager.usedBytes(app)
            )
        )
    }

    private fun startDownload(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        if (gate(app, text(body, "email"), text(body, "deviceId")) == null) {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val title = text(body, "title").trim()
        val channelId = text(body, "channelId").trim()
        val streamUrl = text(body, "streamUrl").trim()
        if (streamUrl.isBlank()) {
            writeJson(socket, 400, mapOf("error" to "Missing stream URL"))
            return
        }
        val item = com.olympus.iptv.record.OfflineDownloadManager.enqueue(app, title, channelId, streamUrl)
        writeJson(socket, 200, mapOf("ok" to true, "download" to item, "downloads" to com.olympus.iptv.data.ProFeatureStore.load(app).downloads))
    }

    private fun deleteDownload(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        if (gate(app, text(body, "email"), text(body, "deviceId")) == null) {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val id = text(body, "id").trim()
        if (id.isNotBlank()) com.olympus.iptv.record.OfflineDownloadManager.delete(app, id)
        writeJson(
            socket,
            200,
            mapOf(
                "ok" to true,
                "downloads" to com.olympus.iptv.data.ProFeatureStore.load(app).downloads,
                "usedBytes" to com.olympus.iptv.record.OfflineDownloadManager.usedBytes(app)
            )
        )
    }

    private fun exportBackup(app: OlympusIptvApp, socket: Socket, email: String?, deviceId: String?) {
        val gate = gate(app, email, deviceId) ?: run {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val lineup = runBlocking { app.playlistStore.lineup(gate.playlist.id) }
        val favorites = runBlocking { app.playlistStore.favoriteIds(gate.playlist.id) }
        val recordings = runBlocking { app.playlistStore.recordingBook(gate.playlist.id) }
        val reminders = com.olympus.iptv.remind.ReminderStore.listed(app)
        val pro = com.olympus.iptv.data.ProFeatureStore.load(app)
        writeJson(
            socket,
            200,
            mapOf(
                "version" to com.olympus.iptv.BuildConfig.VERSION_NAME,
                "exportedAt" to System.currentTimeMillis(),
                "playlistName" to gate.playlist.name,
                "lineup" to lineup,
                "favorites" to favorites,
                "recordings" to recordings,
                "reminders" to reminders,
                "pro" to pro
            )
        )
    }

    private fun importBackup(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        val gate = gate(app, text(body, "email"), text(body, "deviceId")) ?: run {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val backup = body.getAsJsonObject("backup") ?: run {
            writeJson(socket, 400, mapOf("error" to "Invalid backup JSON"))
            return
        }
        var restored = 0
        backup.get("lineup")?.takeIf { it.isJsonObject }?.let { el ->
            runCatching {
                val cfg = gson.fromJson(el, LineupConfig::class.java)
                    .copy(revision = System.currentTimeMillis())
                runBlocking { app.playlistStore.saveLineup(gate.playlist.id, cfg) }
                restored += 1
            }.let { }
        }
        backup.getAsJsonArray("favorites")?.let { arr ->
            val ids = arr.mapNotNull { it.takeIf { !it.isJsonNull }?.asString }.filter { it.isNotBlank() }
            runBlocking { app.playlistStore.saveFavorites(gate.playlist.id, ids, System.currentTimeMillis()) }
            restored += 1
        }
        backup.get("recordings")?.takeIf { it.isJsonObject }?.let { el ->
            runCatching {
                val book = gson.fromJson(el, RecordingBook::class.java)
                    .copy(revision = System.currentTimeMillis())
                runBlocking { app.playlistStore.saveRecordingBook(gate.playlist.id, book) }
                restored += 1
            }.let { }
        }
        backup.get("pro")?.takeIf { it.isJsonObject }?.let { el ->
            runCatching {
                val st = gson.fromJson(el, com.olympus.iptv.data.ProState::class.java)
                com.olympus.iptv.data.ProFeatureStore.save(app, st)
                restored += 1
            }.let { }
        }
        clearGuideCache()
        app.notifyLineupChanged(gate.playlist.id)
        writeJson(socket, 200, mapOf("ok" to true, "restoredSections" to restored))
    }

    private fun liveStatus(app: OlympusIptvApp, socket: Socket) {
        val prof = com.olympus.iptv.data.ProFeatureStore.activeProfile(app)
        val playing = app.lastPlayed
        writeJson(
            socket,
            200,
            mapOf(
                "ok" to true,
                "mode" to "lan",
                "sseActive" to app.isCloudSseActive(),
                "lastSyncAt" to app.lastSyncAt,
                "activeProfile" to mapOf("id" to prof.id, "name" to prof.name, "avatar" to prof.avatar),
                "nowPlaying" to (playing?.let {
                    mapOf("id" to it.id, "name" to it.name, "group" to it.groupTitle.orEmpty())
                })
            )
        )
    }

    private fun forceSyncNow(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        val gate = gate(app, text(body, "email"), text(body, "deviceId"))
        app.nudgeCloudSyncNow()
        gate?.let { app.notifyLineupChanged(it.playlist.id) }
        writeJson(
            socket,
            200,
            mapOf(
                "ok" to true,
                "syncedAt" to System.currentTimeMillis(),
                "sseActive" to app.isCloudSseActive()
            )
        )
    }

    private fun removePlaylist(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        val ok = runCatching {
            val savedEmail = runBlocking { app.playlistStore.session.first()?.email.orEmpty() }
            val email = text(body, "email").ifBlank { savedEmail }
            val deviceId = text(body, "deviceId").ifBlank { runBlocking { app.playlistStore.deviceId() } }
            runBlocking {
                app.clearLocalPlaylist()
                guideHold = null
                logoAllow.clear()
            }
            val intent = android.content.Intent(app, com.olympus.iptv.ui.login.LoginActivity::class.java).apply {
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
            app.startActivity(intent)
            app.appScope.launch {
                runCatching { com.olympus.iptv.vpn.AppTunnel.disconnect(app) }.let { }
                runCatching { app.stopService(android.content.Intent(app, com.olympus.iptv.record.RecordingService::class.java)) }.let { }
                val cloudBase = com.olympus.iptv.BuildConfig.PORTAL_CLOUD_URL.trim().trimEnd('/')
                if (cloudBase.startsWith("http") && email.isNotBlank() && deviceId.isNotBlank()) {
                    runCatching {
                        val token = com.olympus.iptv.playlist.LineupClient(app).ensureDeviceToken(email, deviceId)
                        val payload = gson.toJson(mapOf("email" to email, "deviceId" to deviceId))
                            .toRequestBody("application/json; charset=utf-8".toMediaType())
                        val builder = Request.Builder()
                            .url("$cloudBase/api/playlist/remove")
                            .post(payload)
                            .header("X-Device-Id", deviceId)
                        if (!token.isNullOrBlank()) builder.header("X-Device-Token", token)
                        val apiKey = com.olympus.iptv.BuildConfig.PORTAL_API_KEY.trim()
                        if (apiKey.isNotEmpty()) builder.header("X-Olympus-Api-Key", apiKey)
                        com.olympus.iptv.playlist.HttpClients.shared.newCall(builder.build()).execute().close()
                    }.let { }
                }
            }
        }.isSuccess
        if (ok) {
            writeJson(socket, 200, mapOf("ok" to true))
        } else {
            writeJson(socket, 500, mapOf("error" to "Could not remove playlist"))
        }
    }

    private fun readRecording(app: OlympusIptvApp, socket: Socket, query: Map<String, String>) {
        val gate = gate(app, query["email"], query["deviceId"]) ?: run {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val id = safePart(query["id"])
        val book = runBlocking { app.playlistStore.recordingBook(gate.playlist.id) }
        val item = book.itemsOrEmpty().firstOrNull { it.id == id }
        if (item == null || id == null) {
            writeJson(socket, 404, mapOf("error" to "Recording not found"))
            return
        }
        val name = item.fileName?.takeIf { it.isNotBlank() }
        val file = name?.let { RecordingFiles.file(app, it) }
        if (file == null || !file.isFile) {
            writeJson(socket, 404, mapOf("error" to "That recording is still on the TV. It can be downloaded after it finishes."))
            return
        }
        val download = (name).replace(Regex("[^\\w. -]"), "")
        writeFile(socket, file, "video/mp2t", download.ifBlank { "recording.ts" })
    }

    private fun deleteRecording(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        val gate = gate(app, text(body, "email"), text(body, "deviceId")) ?: run {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val id = safePart(text(body, "id"))
        if (id != null) {
            val book = runBlocking { app.playlistStore.recordingBook(gate.playlist.id) }
            val name = book.itemsOrEmpty().firstOrNull { it.id == id }?.fileName
            if (!name.isNullOrBlank()) RecordingFiles.file(app, name).delete()
        }
        writeJson(socket, 200, mapOf("ok" to true))
    }

    private fun writeRecording(context: Context, socket: Socket, query: Map<String, String>, input: java.io.InputStream, length: Int) {
        val app = context.applicationContext as OlympusIptvApp
        val gate = gate(app, query["email"], query["deviceId"])
        val id = safePart(query["id"])
        if (gate == null || id == null) {
            writeJson(socket, 401, mapOf("error" to "Device not registered"))
            return
        }
        val file = RecordingFiles.file(app, "$id.ts")
        FileOutputStream(file).use { output ->
            val buffer = ByteArray(64 * 1024)
            var left = length
            while (left > 0) {
                val read = input.read(buffer, 0, minOf(buffer.size, left))
                if (read < 0) break
                output.write(buffer, 0, read)
                left -= read
            }
        }
        writeJson(socket, 200, mapOf("ok" to true))
    }

    private fun catalog(app: OlympusIptvApp, playlistId: String): Map<String, Any> {
        val snapshot = app.catalogDb.dashboardSnapshot(playlistId)
        catalogHold?.let { if (it.first === snapshot) return it.second }
        val groups = snapshot.groups.map { group ->
            mapOf(
                "id" to group.id,
                "name" to group.name,
                "kind" to group.kind,
                "count" to group.count,
                "countryId" to group.countryId
            )
        }
        val countries = snapshot.countries.map { country ->
            mapOf("id" to country.id, "label" to country.label, "count" to country.count)
        }
        val body = mapOf(
            "groups" to groups,
            "countries" to countries,
            "channelCount" to snapshot.channelCount
        )
        catalogHold = snapshot to body
        return body
    }

    private fun publicFavorites(
        app: OlympusIptvApp,
        playlistId: String,
        page: com.olympus.iptv.data.FavoritePage? = null
    ): Map<String, Any> {
        val loaded = page ?: runBlocking { app.playlistStore.favoritePage(playlistId) }
        val ids = loaded.ids
        val revision = loaded.revision
        val lineup = loaded.lineup
        val labels = LinkedHashMap<String, String>()
        val logos = LinkedHashMap<String, String>()
        val names = lineup.channelNames.orEmpty()
        val grouped = LinkedHashMap<String, MutableList<Pair<String, String>>>()
        for (key in ids) {
            val split = key.indexOf(':')
            if (split <= 0) continue
            val bucket = when (key.substring(0, split)) {
                "vod" -> CatalogDb.VOD
                "series" -> CatalogDb.SERIES
                else -> CatalogDb.LIVE
            }
            grouped.getOrPut(bucket) { ArrayList() }.add(key to key.substring(split + 1))
        }
        for ((bucket, pairs) in grouped) {
            val found = app.catalogDb.readChannelsByIds(playlistId, bucket, pairs.map { it.second }).associateBy { it.id }
            for ((key, id) in pairs) {
                val channel = found[id] ?: continue
                labels[key] = names[channel.id] ?: channel.name
                val logo = channel.logoUrl.orEmpty()
                if (logo.isNotBlank()) {
                    logos[key] = logo
                    rememberLogo(logo)
                }
            }
        }
        return mapOf(
            "ids" to ids,
            "removed" to removed[playlistId].orEmpty(),
            "revision" to revision,
            "labels" to labels,
            "logos" to logos
        )
    }

    private fun guide(app: OlympusIptvApp, playlistId: String): List<AutoFavorites.GuideChannel> {
        val stamp = app.catalogDb.libraryStamp(playlistId)
        val held = guideHold
        if (held != null && held.playlistId == playlistId && held.stamp == stamp) return held.rows
        val merged = LinkedHashMap<String, AutoFavorites.GuideChannel>()
        for (row in app.catalogDb.liveGuide(playlistId)) merged[row.id] = row
        for (row in app.catalogDb.localCandidateChannels(playlistId)) {
            merged.putIfAbsent(row.id, AutoFavorites.GuideChannel(row.id, row.name, row.group))
        }
        val rows = merged.values.toList()
        if (rows.isNotEmpty()) guideHold = GuideHold(playlistId, stamp, rows)
        return rows
    }

    private fun serveLogo(app: OlympusIptvApp, socket: Socket, target: String) {
        if (!publicLogo(target)) {
            writeJson(socket, 404, mapOf("error" to "Logo unavailable"))
            return
        }
        val playlistId = session(app)?.id.orEmpty()
        val allowed = logoAllow[target] ?: app.catalogDb.hasLogo(playlistId, target).also { logoAllow[target] = it }
        if (!allowed) {
            writeJson(socket, 404, mapOf("error" to "Logo unavailable"))
            return
        }
        val digest = MessageDigest.getInstance("SHA-1").digest(target.toByteArray())
        val hexChars = "0123456789abcdef"
        val hashBuf = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            hashBuf[i * 2] = hexChars[v ushr 4]
            hashBuf[i * 2 + 1] = hexChars[v and 0x0F]
        }
        val hash = String(hashBuf)
        logoMemCache.get(hash)?.let { (cachedType, cachedBytes) ->
            writeBytes(socket, 200, cachedType, cachedBytes, "public, max-age=86400, immutable", allowGzip = false)
            return
        }
        val file = File(app.cacheDir, "dashboard-logos/$hash")
        val typeFile = File(app.cacheDir, "dashboard-logos/$hash.type")
        if (!file.isFile || System.currentTimeMillis() - file.lastModified() > 7L * 24 * 60 * 60 * 1000) {
            val acquired = logoFetchLimiter.tryAcquire(2, TimeUnit.SECONDS)
            if (!acquired) {
                writeJson(socket, 503, mapOf("error" to "Logo fetch busy"))
                return
            }
            var fresh: Pair<String, ByteArray>? = null
            try {
                val request = Request.Builder().url(target).header("User-Agent", "Olympus-IPTV").build()
                fresh = runCatching {
                    logos.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) return@use null
                        val type = response.header("Content-Type").orEmpty().substringBefore(";").ifBlank { "image/jpeg" }
                        if (!type.startsWith("image/")) return@use null
                        val declared = response.body.contentLength()
                        if (declared > MAX_LOGO_BYTES) return@use null
                        val source = response.body.source()
                        val buffer = okio.Buffer()
                        var read = 0L
                        while (!source.exhausted()) {
                            val chunk = source.read(buffer, 64 * 1024)
                            if (chunk < 0) break
                            read += chunk
                            if (read > MAX_LOGO_BYTES) {
                                buffer.clear()
                                return@use null
                            }
                        }
                        val bytes = buffer.readByteArray()
                        file.parentFile?.mkdirs()
                        file.writeBytes(bytes)
                        typeFile.writeText(type)
                        val entry = type to bytes
                        logoMemCache.put(hash, entry)
                        entry
                    }
                }.getOrNull()
            } finally {
                logoFetchLimiter.release()
            }
            if (fresh != null) {
                writeBytes(socket, 200, fresh.first, fresh.second, "public, max-age=86400, immutable", allowGzip = false)
                return
            }
            if (!file.isFile) {
                writeJson(socket, 404, mapOf("error" to "Logo unavailable"))
                return
            }
        }
        val type = if (typeFile.isFile) typeFile.readText() else "image/jpeg"
        val diskBytes = runCatching { file.readBytes() }.getOrNull()
        if (diskBytes != null) {
            logoMemCache.put(hash, type to diskBytes)
            writeBytes(socket, 200, type, diskBytes, "public, max-age=86400, immutable", allowGzip = false)
        } else {
            writeFile(socket, file, type, null)
        }
    }

    private fun rememberLogo(url: String?) {
        if (url.isNullOrBlank() || !publicLogo(url)) return
        if (logoAllow.size >= LOGO_ALLOW_CAP) {
            val drop = logoAllow.keys.take(logoAllow.size / 4)
            for (key in drop) logoAllow.remove(key)
        }
        logoAllow[url] = true
    }

    fun clearGuideCache() {
        guideHold = null
        catalogHold = null
        synchronized(groupPageCacheLock) { groupPageCache.clear() }
    }

    private fun publicLogo(value: String): Boolean {
        val host = runCatching { java.net.URI(value).host?.lowercase(Locale.US) }.getOrNull() ?: return false
        if (!value.startsWith("http://") && !value.startsWith("https://")) return false
        if (host == "localhost" || host.endsWith(".local") || host == "127.0.0.1") return false
        if (host.startsWith("10.") || host.startsWith("192.168.") || host.startsWith("169.254.")) return false
        if (host.startsWith("172.")) {
            val second = host.removePrefix("172.").substringBefore('.').toIntOrNull() ?: return true
            if (second in 16..31) return false
        }
        return true
    }

    private data class Gate(val playlist: SavedPlaylist, val deviceId: String, val isRemote: Boolean = false)

    private fun gate(app: OlympusIptvApp, email: String?, deviceId: String?): Gate? {
        val session = session(app) ?: return null
        val saved = session.email?.trim()?.lowercase().orEmpty()
        val postedEmail = email?.trim()?.lowercase().orEmpty()
        val postedDevice = deviceId?.trim().orEmpty()
        if (saved.isBlank() || postedEmail != saved || postedDevice.isBlank()) return null
        val id = cachedDeviceId ?: runBlocking { app.playlistStore.deviceId() }.also { cachedDeviceId = it }
        return Gate(session, postedDevice, isRemote = postedDevice != id)
    }

    private fun session(app: OlympusIptvApp): SavedPlaylist? = runBlocking { app.playlistStore.session.first() }

    private fun filled(config: LineupConfig): LineupConfig = LineupConfig(
        groupOrder = config.groupOrder ?: emptyList(),
        hiddenGroups = config.hiddenGroups ?: emptyList(),
        hiddenChannels = config.hiddenChannels ?: emptyList(),
        groupNames = config.groupNames ?: emptyMap(),
        channelNames = config.channelNames ?: emptyMap(),
        channelOrder = config.channelOrder ?: emptyMap(),
        hiddenCountries = config.hiddenCountries ?: emptyList(),
        includeInternational = config.includeInternational ?: false,
        namePrefixes = config.namePrefixes ?: emptyList(),
        nameSuffixes = config.nameSuffixes ?: emptyList(),
        nameEpg = config.nameEpg ?: false,
        autoCleanNames = config.autoCleanNames ?: true,
        groupFind = config.groupFind,
        groupReplace = config.groupReplace,
        groupPins = config.groupPins,
        revision = config.revision ?: 0L
    )

    private fun setupStatus(app: OlympusIptvApp, socket: Socket) {
        val current = session(app)
        val ready = current != null && !current.email.isNullOrBlank() && when (current.type) {
            PlaylistType.M3U -> !current.m3uUrl.isNullOrBlank()
            PlaylistType.XTREAM -> !current.xtreamHost.isNullOrBlank()
        }
        val deviceId = runCatching { kotlinx.coroutines.runBlocking { app.playlistStore.deviceId() } }.getOrDefault("")
        writeJson(
            socket,
            200,
            mapOf(
                "ready" to ready,
                "email" to current?.email.orEmpty(),
                "deviceId" to deviceId
            )
        )
    }

    private fun setupAccount(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        val email = text(body, "email")
        val zip = text(body, "zip").filter { it.isDigit() }
        if (!email.contains("@") || zip.length != 5) {
            writeJson(socket, 400, mapOf("error" to "Email and a 5-digit ZIP are required"))
            return
        }
        val home = lookupZip(zip)
        if (home == null) {
            writeJson(socket, 400, mapOf("error" to "That ZIP code was not found"))
            return
        }
        val includeVod = flag(body, "includeVod", true)
        val includeInternational = flag(body, "includeInternational", false)
        val playlist = try {
            buildSetupPlaylist(body, email, zip, home, includeVod, includeInternational, session(app))
        } catch (error: Exception) {
            writeJson(socket, 400, mapOf("error" to (error.message ?: "Check the playlist details")))
            return
        }
        val ok = try {
            runBlocking {
                kotlinx.coroutines.withTimeoutOrNull(20_000L) { PlaylistLoader().validate(playlist) }
            }
        } catch (error: Exception) {
            writeJson(socket, 400, mapOf("error" to (error.message ?: "Could not reach the playlist")))
            return
        }
        if (ok != true) {
            writeJson(
                socket,
                400,
                mapOf("error" to "The provider did not answer. Check the URL, username, and password.")
            )
            return
        }
        val deviceId = runBlocking {
            app.playlistStore.saveSession(playlist)
            app.resetProviderLogin()
            val lineup = app.playlistStore.lineup(playlist.id)
            val isFresh = (lineup.revision ?: 0L) == 0L
            app.playlistStore.saveLineup(
                playlist.id,
                lineup.copy(
                    includeInternational = includeInternational,
                    hiddenGroups = if (isFresh) emptyList() else lineup.hiddenGroups,
                    hiddenCountries = if (isFresh) emptyList() else lineup.hiddenCountries,
                    revision = System.currentTimeMillis()
                )
            )
            app.playlistStore.deviceId()
        }
        clearGuideCache()
        CatalogIngest.start(app, playlist)
        app.ensureCatalogRefreshLoop()
        writeJson(
            socket,
            200,
            mapOf(
                "ok" to true,
                "email" to email.trim().lowercase(Locale.US),
                "deviceId" to deviceId
            )
        )
    }

    private fun buildSetupPlaylist(
        body: JsonObject,
        email: String,
        zip: String,
        home: Triple<Double, Double, String>,
        includeVod: Boolean,
        includeInternational: Boolean,
        existing: SavedPlaylist?
    ): SavedPlaylist {
        val mode = text(body, "mode")
        return if (mode == "m3u") {
            val url = text(body, "url")
            require(url.startsWith("http")) { "M3U URL required" }
            SavedPlaylist(
                id = PlaylistStore.reuseId(existing, PlaylistType.M3U, url, text(body, "username"), url),
                name = email.substringBefore("@"),
                type = PlaylistType.M3U,
                m3uUrl = url,
                username = text(body, "username"),
                password = text(body, "password"),
                includeVod = includeVod,
                includeInternational = includeInternational,
                email = email,
                homeZip = zip,
                homeCountry = home.third,
                homeLat = home.first,
                homeLon = home.second
            )
        } else {
            val host = text(body, "host")
            val user = text(body, "username")
            val pass = text(body, "password")
            require(host.isNotBlank()) { "Host required" }
            require(user.isNotBlank()) { "Username required" }
            require(pass.isNotBlank()) { "Password required" }
            val normalized = XtreamClient.normalizeHost(host)
            SavedPlaylist(
                id = PlaylistStore.reuseId(existing, PlaylistType.XTREAM, normalized, user, host),
                name = user,
                type = PlaylistType.XTREAM,
                xtreamHost = normalized,
                xtreamUsername = user,
                xtreamPassword = pass,
                username = user,
                password = pass,
                includeVod = includeVod,
                includeInternational = includeInternational,
                email = email,
                homeZip = zip,
                homeCountry = home.third,
                homeLat = home.first,
                homeLon = home.second
            )
        }
    }

    private fun lookupZip(zip: String): Triple<Double, Double, String>? =
        com.olympus.iptv.data.ZipLocator.resolve(zip)?.let { Triple(it.lat, it.lon, it.country) }

    private fun flag(body: JsonObject, key: String, fallback: Boolean): Boolean {
        if (!body.has(key) || !body.get(key).isJsonPrimitive) return fallback
        val value = body.get(key).asJsonPrimitive
        return if (value.isBoolean) value.asBoolean else fallback
    }

    private data class PlexPin(val clientId: String, val pinId: String, val code: String)

    private fun sources(app: OlympusIptvApp, socket: Socket, email: String?, deviceId: String?) {
        if (gate(app, email, deviceId) == null) {
            writeJson(socket, 400, mapOf("error" to "Email and device ID are required"))
            return
        }
        writeJson(socket, 200, sourcePayload(app))
    }

    private fun saveSources(app: OlympusIptvApp, socket: Socket, body: JsonObject) {
        if (gate(app, text(body, "email"), text(body, "deviceId")) == null) {
            writeJson(socket, 400, mapOf("error" to "Email and device ID are required"))
            return
        }
        if (text(body, "action") == "plex-poll") {
            val pin = plexPin
            if (pin == null) {
                writeJson(socket, 400, mapOf("error" to "Start a Plex link first."))
                return
            }
            val token = runCatching { com.olympus.iptv.sources.PlexApi.poll(pin.clientId, pin.pinId) }.getOrNull()
            if (token.isNullOrBlank()) {
                val waiting = sourcePayload(app).toMutableMap()
                waiting["pending"] = true
                waiting["code"] = pin.code
                writeJson(socket, 200, waiting)
                return
            }
            val linked = runCatching {
                com.olympus.iptv.sources.PlexApi.linkServer(pin.clientId, token)
            }
            val link = linked.getOrElse {
                writeJson(socket, 400, mapOf("error" to "Plex signed in, but no server answered."))
                return
            }
            val book = com.olympus.iptv.sources.SourcesStore.read(app)
            com.olympus.iptv.sources.SourcesStore.write(app, book.copy(plex = link))
            plexPin = null
            val done = sourcePayload(app).toMutableMap()
            done["ok"] = true
            done["message"] = "Plex linked."
            writeJson(socket, 200, done)
            return
        }
        val saved = runCatching { applySourceAction(app, body) }
        saved.onSuccess { message ->
            val payload = sourcePayload(app).toMutableMap()
            payload["ok"] = true
            payload["message"] = message
            if (message.startsWith("plex:")) {
                payload["message"] = "Open plex.tv/link and enter this code."
                payload["code"] = message.substringAfter("plex:")
            }
            writeJson(socket, 200, payload)
        }.onFailure { error ->
            val message = (error as? com.olympus.iptv.sources.SourceException)?.message
                ?: "That source did not accept the sign-in."
            writeJson(socket, 400, mapOf("error" to message))
        }
    }

    private fun applySourceAction(app: OlympusIptvApp, body: JsonObject): String {
        val book = com.olympus.iptv.sources.SourcesStore.read(app)
        when (text(body, "action")) {
            "jellyfin", "emby" -> {
                val kind = if (text(body, "action") == "emby") "emby" else "jellyfin"
                val address = text(body, "address")
                val user = text(body, "username")
                val secret = text(body, "password")
                if (address.isBlank() || user.isBlank() || secret.isBlank()) {
                    throw com.olympus.iptv.sources.SourceException("Address, username, and password are required")
                }
                val deviceId = book.servers().firstOrNull()?.deviceId?.takeIf { it.isNotBlank() }
                    ?: java.util.UUID.randomUUID().toString()
                val link = com.olympus.iptv.sources.JellyfinApi.signIn(address, user, secret, deviceId).copy(kind = kind)
                val next = book.servers().filterNot { it.url == link.url } + link
                com.olympus.iptv.sources.SourcesStore.write(app, book.copy(jellyfin = next))
                return if (kind == "emby") "Emby server saved." else "Jellyfin saved."
            }
            "emby-connect" -> {
                val account = text(body, "username")
                val secret = text(body, "password")
                if (account.isBlank() || secret.isBlank()) {
                    throw com.olympus.iptv.sources.SourceException("Email and password are required")
                }
                val deviceId = book.servers().firstOrNull()?.deviceId?.takeIf { it.isNotBlank() }
                    ?: java.util.UUID.randomUUID().toString()
                val links = com.olympus.iptv.sources.EmbyConnect.signIn(account, secret, deviceId).map { it.copy(kind = "emby") }
                val urls = links.map { it.url }.toSet()
                val next = book.servers().filterNot { it.url in urls } + links
                com.olympus.iptv.sources.SourcesStore.write(app, book.copy(jellyfin = next))
                return "Emby Connect saved ${links.size} server${if (links.size == 1) "" else "s"}."
            }
            "jellyseerr" -> {
                val address = text(body, "address")
                val key = text(body, "apiKey").ifBlank { book.jellyseerr?.apiKey.orEmpty() }
                val link = com.olympus.iptv.sources.JellyseerrApi.check(address, key)
                com.olympus.iptv.sources.SourcesStore.write(app, book.copy(jellyseerr = link))
                return "Jellyseerr saved."
            }
            "music" -> {
                val address = text(body, "address")
                val user = text(body, "username")
                val secret = text(body, "password").ifBlank { book.music?.password.orEmpty() }
                val link = com.olympus.iptv.sources.MusicLink(
                    com.olympus.iptv.sources.sourceUrl(address),
                    user,
                    secret
                )
                com.olympus.iptv.sources.MusicApi.ping(link)
                com.olympus.iptv.sources.SourcesStore.write(app, book.copy(music = link))
                return "Music server saved."
            }
            "remove-server" -> {
                val id = text(body, "userId")
                val next = book.servers().filterNot { it.userId == id }
                com.olympus.iptv.sources.SourcesStore.write(app, book.copy(jellyfin = next))
                return "Server removed."
            }
            "remove-jellyseerr" -> {
                com.olympus.iptv.sources.SourcesStore.write(app, book.copy(jellyseerr = null))
                return "Jellyseerr removed."
            }
            "remove-music" -> {
                com.olympus.iptv.sources.SourcesStore.write(app, book.copy(music = null))
                return "Music server removed."
            }
            "remove-plex" -> {
                plexPin = null
                com.olympus.iptv.sources.SourcesStore.write(app, book.copy(plex = null))
                return "Plex removed."
            }
            "plex-start" -> {
                val clientId = book.plex?.clientId?.takeIf { it.isNotBlank() }
                    ?: com.olympus.iptv.sources.PlexApi.newClientId()
                val pin = com.olympus.iptv.sources.PlexApi.createPin(clientId)
                plexPin = PlexPin(clientId, pin.first, pin.second)
                return "plex:${pin.second}"
            }
            else -> throw com.olympus.iptv.sources.SourceException("Choose a source to save.")
        }
    }

    private fun sourcePayload(app: OlympusIptvApp): Map<String, Any?> {
        val book = com.olympus.iptv.sources.SourcesStore.read(app)
        val servers = book.servers().map { server ->
            mapOf(
                "userId" to server.userId,
                "name" to server.name,
                "url" to server.url,
                "username" to server.username,
                "kind" to server.kind.ifBlank { "server" }
            )
        }
        val request = book.jellyseerr
        val music = book.music
        val plex = book.plex
        return mapOf(
            "servers" to servers,
            "jellyseerr" to mapOf(
                "url" to request?.url.orEmpty(),
                "linked" to (request != null && request.apiKey.isNotBlank())
            ),
            "music" to mapOf(
                "url" to music?.url.orEmpty(),
                "username" to music?.username.orEmpty(),
                "linked" to (music != null && music.url.isNotBlank())
            ),
            "plex" to mapOf(
                "serverName" to plex?.serverName.orEmpty(),
                "serverUrl" to plex?.serverUrl.orEmpty(),
                "linked" to (plex != null && plex.token.isNotBlank())
            )
        )
    }

    private fun text(body: JsonObject, key: String): String =
        if (body.has(key) && body.get(key).isJsonPrimitive) body.get(key).asString.trim() else ""

    private fun json(body: ByteArray): JsonObject {
        if (body.isEmpty()) return JsonObject()
        return runCatching { JsonParser.parseString(body.toString(Charsets.UTF_8)).asJsonObject }.getOrDefault(JsonObject())
    }

    private fun privateClient(address: InetAddress?): Boolean {
        if (address == null) return false
        if (address.isLoopbackAddress || address.isLinkLocalAddress) return true
        val host = address.hostAddress?.removePrefix("::ffff:")?.substringBefore('%') ?: return false
        if (host == "127.0.0.1" || host == "::1") return true
        if (ipv4Site(address) != null || host.startsWith("169.254.")) return true
        return address.isSiteLocalAddress
    }

    private fun safePart(value: String?): String? {
        val clean = value?.trim().orEmpty()
        if (clean.isBlank() || clean.contains('/') || clean.contains('\\') || clean.contains("..")) return null
        return clean
    }

    private fun pageBytes(context: Context): ByteArray {
        page?.let { return it }
        val bytes = context.assets.open("dashboard/index.html").use { it.readBytes() }
        page = bytes
        return bytes
    }

    private fun pageGzipBytes(context: Context): ByteArray? {
        pageGzip?.let { return it }
        val bytes = runCatching {
            context.assets.open("dashboard/portal-page.pack").use { it.readBytes() }
        }.getOrNull() ?: return null
        pageGzip = bytes
        return bytes
    }

    private fun writePortalPage(socket: Socket, context: Context) {
        val useGzip = requestGzip.get() == true
        val packed = if (useGzip) pageGzipBytes(context) else null
        val payload = packed ?: pageBytes(context)
        val etag = "ui-${com.olympus.iptv.BuildConfig.VERSION_CODE}-${payload.size}-${if (packed != null) "gz" else "raw"}"
        if (notModified(etag)) {
            writeNotModified(socket, etag)
            return
        }
        writePrepared(socket, 200, "text/html; charset=utf-8", payload, "private, no-cache", gzip = packed != null, etag = etag)
    }

    private fun writePrepared(
        socket: Socket,
        code: Int,
        type: String,
        body: ByteArray,
        cache: String,
        gzip: Boolean,
        etag: String? = null
    ) {
        val encoding = if (gzip) "Content-Encoding: gzip\r\nVary: Accept-Encoding\r\n" else ""
        val etagHead = if (etag != null) "ETag: \"$etag\"\r\n" else ""
        val output = BufferedOutputStream(socket.getOutputStream())
        val head = "HTTP/1.1 $code ${reason(code)}\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n$encoding$etagHead" +
            "Cache-Control: $cache\r\nConnection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.UTF_8))
        output.write(body)
        output.flush()
    }

    private fun logoBytes(context: Context): ByteArray {
        logo?.let { return it }
        val bytes = context.assets.open("dashboard/logo.png").use { it.readBytes() }
        logo = bytes
        return bytes
    }

    private fun decodeQuery(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val values = HashMap<String, String>()
        for (part in raw.split("&")) {
            val split = part.indexOf('=')
            val key = URLDecoder.decode(if (split < 0) part else part.substring(0, split), "UTF-8")
            val value = URLDecoder.decode(if (split < 0) "" else part.substring(split + 1), "UTF-8")
            values[key] = value
        }
        return values
    }

    private fun readHeader(input: java.io.InputStream): String? {
        val buffer = ByteArray(16384)
        var count = 0
        var patternState = 0
        while (count < buffer.size) {
            val next = input.read()
            if (next < 0) return null
            buffer[count++] = next.toByte()
            when (patternState) {
                0 -> if (next == '\r'.code) patternState = 1
                1 -> if (next == '\n'.code) patternState = 2 else patternState = if (next == '\r'.code) 1 else 0
                2 -> if (next == '\r'.code) patternState = 3 else patternState = 0
                3 -> if (next == '\n'.code) {
                    return String(buffer, 0, count, Charsets.UTF_8)
                } else {
                    patternState = if (next == '\r'.code) 1 else 0
                }
            }
        }
        return null
    }

    private fun readBytes(input: java.io.InputStream, length: Int): ByteArray {
        val bytes = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(bytes, offset, length - offset)
            if (read < 0) break
            offset += read
        }
        return if (offset == length) bytes else bytes.copyOf(offset)
    }

    private fun notModified(etag: String): Boolean {
        val inbound = requestValidator.get()?.trim()?.removePrefix("W/")?.trim()?.trim('"')
        return !inbound.isNullOrBlank() && inbound == etag
    }

    private fun writeNotModified(socket: Socket, etag: String) {
        val output = BufferedOutputStream(socket.getOutputStream())
        val head = "HTTP/1.1 304 Not Modified\r\nETag: \"$etag\"\r\nCache-Control: private, no-cache\r\n" +
            "Content-Length: 0\r\nConnection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.UTF_8))
        output.flush()
    }

    private fun writeJson(socket: Socket, code: Int, body: Any, etag: String? = null) {
        val cache = if (etag == null) "no-store" else "private, no-cache"
        val extra = if (etag == null) "" else "ETag: \"$etag\"\r\n"
        writeBytes(
            socket,
            code,
            "application/json; charset=utf-8",
            gson.toJson(body).toByteArray(Charsets.UTF_8),
            cache,
            extraHeaders = extra
        )
    }

    private fun writeBytes(
        socket: Socket,
        code: Int,
        type: String,
        body: ByteArray,
        cache: String,
        download: String? = null,
        allowGzip: Boolean = true,
        extraHeaders: String = ""
    ) {
        val compressible = allowGzip && (
            type.startsWith("text/") ||
                type.startsWith("application/json") ||
                type.startsWith("application/javascript")
            )
        val payload = if (compressible && requestGzip.get() == true && body.size >= 512) {
            gzipBytes(body)
        } else {
            null
        }
        val outBody = payload ?: body
        val encoding = if (payload != null) "Content-Encoding: gzip\r\nVary: Accept-Encoding\r\n" else ""
        val output = BufferedOutputStream(socket.getOutputStream())
        val disposition = if (download == null) "" else "Content-Disposition: attachment; filename=\"$download\"\r\n"
        val head = "HTTP/1.1 $code ${reason(code)}\r\nContent-Type: $type\r\nContent-Length: ${outBody.size}\r\n$encoding$disposition$extraHeaders" +
            "Cache-Control: $cache\r\nConnection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.UTF_8))
        output.write(outBody)
        output.flush()
    }

    private fun gzipBytes(body: ByteArray): ByteArray {
        val sink = ByteArrayOutputStream(body.size / 2)
        GZIPOutputStream(sink).use { gzip -> gzip.write(body) }
        return sink.toByteArray()
    }

    private fun writeFile(socket: Socket, file: File, type: String, download: String?) {
        val output = BufferedOutputStream(socket.getOutputStream())
        val disposition = if (download == null) "" else "Content-Disposition: attachment; filename=\"$download\"\r\n"
        val head = "HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${file.length()}\r\n$disposition" +
            "Cache-Control: private, max-age=3600\r\nConnection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.UTF_8))
        file.inputStream().use { input -> input.copyTo(output) }
        output.flush()
    }

    private fun reason(code: Int): String = when (code) {
        200 -> "OK"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        413 -> "Payload Too Large"
        else -> "Error"
    }
}
