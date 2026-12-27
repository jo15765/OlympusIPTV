package com.olympus.iptv.playlist

import android.content.Context
import okhttp3.Cache
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import javax.net.SocketFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

object HttpClients {
    private const val CACHE_BYTES = 50L * 1024L * 1024L
    private const val CACHE_BYTES_LOW_RAM = 20L * 1024L * 1024L
    private const val DNS_TTL_MS = 60_000L

    private data class DnsEntry(val addresses: List<InetAddress>, val expiresAt: Long)

    private val dnsCache = ConcurrentHashMap<String, DnsEntry>()

    private val fastDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val now = System.currentTimeMillis()
            val hit = dnsCache[hostname]
            if (hit != null && hit.expiresAt > now) return hit.addresses
            val resolved = Dns.SYSTEM.lookup(hostname)
            val ordered = if (resolved.size > 1) {
                resolved.sortedBy { if (it is Inet4Address) 0 else 1 }
            } else {
                resolved
            }
            if (dnsCache.size > 128) dnsCache.clear()
            dnsCache[hostname] = DnsEntry(ordered, now + DNS_TTL_MS)
            return ordered
        }
    }

    @Volatile private var cacheDir: File? = null
    @Volatile private var lowRamDevice = false

    fun install(context: Context) {
        val app = context.applicationContext
        cacheDir = File(app.cacheDir, "http-shared")
        lowRamDevice = com.olympus.iptv.ui.DeviceForm.isLowRam(app)
    }

    fun warm(hosts: List<String>) {
        val unique = hosts.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(5)
        if (unique.isEmpty()) return
        Thread {
            val client = shared
            for (host in unique) {
                runCatching { fastDns.lookup(host) }.let { }
                runCatching {
                    client.newCall(
                        Request.Builder().url("https://$host/").head().build()
                    ).execute().close()
                }.let { }
            }
        }.apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY + 1
        }.start()
    }

    fun warmDns(hosts: List<String>) {
        val unique = hosts.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(4)
        if (unique.isEmpty()) return
        Thread({
            for (host in unique) {
                runCatching { fastDns.lookup(host) }.let { }
            }
        }, "dns-warm").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY + 1
        }.start()
    }

    fun warmStreamHosts(urls: List<String>) {
        val origins = urls.mapNotNull { raw ->
            runCatching {
                val uri = java.net.URI(raw)
                val host = uri.host?.takeIf { it.isNotBlank() } ?: return@runCatching null
                val scheme = uri.scheme?.lowercase()?.takeIf { it == "http" || it == "https" } ?: "http"
                val port = if (uri.port > 0) ":${uri.port}" else ""
                Triple(host, "$scheme://$host$port/", raw)
            }.getOrNull()
        }.distinctBy { it.second }.take(4)
        if (origins.isEmpty()) return
        Thread({
            val probe = stream.newBuilder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .callTimeout(3, TimeUnit.SECONDS)
                .build()
            for ((host, rootUrl, _) in origins) {
                runCatching { fastDns.lookup(host) }.let { }
                runCatching {
                    probe.newCall(Request.Builder().url(rootUrl).head().build()).execute().close()
                }.let { }
            }
        }, "stream-warm").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY + 1
        }.start()
    }

    fun evictConnections() {
        LiveHop.clear()
        dnsCache.clear()
        runCatching { shared.dispatcher.cancelAll() }.let { }
        runCatching { xtream.dispatcher.cancelAll() }.let { }
        runCatching { stream.dispatcher.cancelAll() }.let { }
        runCatching { shared.connectionPool.evictAll() }.let { }
        runCatching { xtream.connectionPool.evictAll() }.let { }
        runCatching { stream.connectionPool.evictAll() }.let { }
    }

    val shared: OkHttpClient by lazy { buildShared() }

    val xtream: OkHttpClient by lazy {
        shared.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .followRedirects(true)
            .protocols(listOf(Protocol.HTTP_1_1))
            .dispatcher(Dispatcher().apply { maxRequestsPerHost = 16 })
            .build()
    }

    val scrobble: OkHttpClient by lazy {
        shared.newBuilder()
            .callTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    private val streamSockets = object : SocketFactory() {
        private val delegate = getDefault()
        override fun createSocket(): Socket = enlarge(delegate.createSocket())
        override fun createSocket(host: String, port: Int): Socket = enlarge(delegate.createSocket(host, port))
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
            enlarge(delegate.createSocket(host, port, local, localPort))
        override fun createSocket(address: InetAddress, port: Int): Socket =
            enlarge(delegate.createSocket(address, port))
        override fun createSocket(address: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
            enlarge(delegate.createSocket(address, port, local, localPort))
        private fun enlarge(socket: Socket): Socket = socket.apply {
            receiveBufferSize = 1024 * 1024
            tcpNoDelay = true
        }
    }

    val stream: OkHttpClient by lazy {
        val poolSize = if (lowRamDevice) 4 else 8
        OkHttpClient.Builder()
            .dns(fastDns)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(0, TimeUnit.MILLISECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .connectionPool(ConnectionPool(poolSize, 2, TimeUnit.MINUTES))
            .dispatcher(Dispatcher().apply {
                maxRequests = 12
                maxRequestsPerHost = 4
            })
            .protocols(listOf(Protocol.HTTP_1_1))
            .socketFactory(streamSockets)
            .retryOnConnectionFailure(true)
            .cache(null)
            .build()
    }

    val streamDataSourceFactory: androidx.media3.datasource.okhttp.OkHttpDataSource.Factory by lazy {
        androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(stream)
            .setUserAgent("Olympus-IPTV")
    }

    private fun buildShared(): OkHttpClient {
        val dir = cacheDir ?: File(System.getProperty("java.io.tmpdir"), "olympus-http")
        val maxCache = if (lowRamDevice) CACHE_BYTES_LOW_RAM else CACHE_BYTES
        val poolSize = if (lowRamDevice) 8 else 16
        return OkHttpClient.Builder()
            .dns(fastDns)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(poolSize, 5, TimeUnit.MINUTES))
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .cache(Cache(dir, maxCache))
            .retryOnConnectionFailure(true)
            .addInterceptor { chain ->
                val host = chain.request().url.host
                if (host.endsWith(".")) {
                    throw IOException("Refusing trailing-dot host")
                }
                chain.proceed(chain.request())
            }
            .build()
    }
}
