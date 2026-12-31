package com.olympus.iptv.vpn

import com.olympus.iptv.AppLog
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

internal class StreamTunnel(
    private val config: TunnelConfig,
    private val backup: TunnelConfig?,
    private val onReady: (String) -> Unit,
    private val onFailed: (String) -> Unit
) {
    @Volatile private var running = false
    @Volatile private var session: WgHandshake? = null
    @Volatile var proxyPort: Int = 0
        private set
    private val sendLock = Any()
    private val sessions = ConcurrentHashMap<Int, TcpLink>()
    private val dnsWaiters = ConcurrentHashMap<Int, DnsWait>()
    private val dnsCache = ConcurrentHashMap<String, DnsHit>()
    private val nextPort = AtomicInteger(41000)
    private val nextIpId = AtomicInteger(1)
    private val nextDns = AtomicInteger(1)
    private var udp: DatagramSocket? = null
    private var proxy: ServerSocket? = null
    private val innerQueue = LinkedBlockingQueue<ByteArray>(2048)
    private val rxBytes = AtomicLong(0)
    @Volatile private var rxLoggedAt = 0L
    private var localIp = WgPackets.ipBytes(config.address.substringBefore("/").substringBefore(",").trim())
        ?: byteArrayOf(10, 0, 0, 2)
    private val pool = Executors.newCachedThreadPool()

    fun start() {
        running = true
        thread(name = "wg-inner", isDaemon = true) {
            while (running) {
                val packet = try {
                    innerQueue.poll(200, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    null
                }
                if (packet != null) runCatching { onInner(packet, packet.size) }
                sessions.values.forEach { link -> runCatching { link.tick() } }
            }
        }
        thread(name = "wg-stream", isDaemon = true) {
            try {
                runTunnel()
            } catch (error: Exception) {
                if (running) onFailed(error.message ?: "The stream tunnel stopped.")
            }
        }
    }

    fun stop() {
        running = false
        session = null
        runCatching { udp?.close() }
        runCatching { proxy?.close() }
        sessions.values.forEach { it.close() }
        sessions.clear()
        dnsCache.clear()
        innerQueue.clear()
        pool.shutdownNow()
    }

    fun ready(): Boolean = running && session != null && proxyPort > 0

    fun openHttp(url: String, userAgent: String, referer: String?): TunnelHttp? {
        if (!ready()) return null
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return null
        if (!uri.scheme.equals("http", ignoreCase = true)) return null
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
        val port = if (uri.port > 0) uri.port else 80
        val dest = resolve(host) ?: return null
        val link = openTcp(dest, port) ?: return null
        val path = buildString {
            append(uri.rawPath?.ifBlank { "/" } ?: "/")
            if (!uri.rawQuery.isNullOrBlank()) {
                append('?')
                append(uri.rawQuery)
            }
        }
        val request = buildString {
            append("GET ").append(path).append(" HTTP/1.1\r\n")
            append("Host: ").append(host)
            if (port != 80) append(':').append(port)
            append("\r\n")
            append("User-Agent: ").append(userAgent.ifBlank { "Olympus-IPTV" }).append("\r\n")
            append("Accept: */*\r\n")
            append("Accept-Encoding: identity\r\n")
            append("Connection: close\r\n")
            if (!referer.isNullOrBlank()) append("Referer: ").append(referer).append("\r\n")
            append("\r\n")
        }
        return try {
            link.write(request.toByteArray())
            val header = readHttpHeader(link) ?: run {
                AppLog.info("VPN", "Tunnel HTTP header missed")
                link.close()
                return null
            }
            TunnelHttp(link, header)
        } catch (error: Exception) {
            AppLog.info("VPN", "Tunnel HTTP open failed ${error.javaClass.simpleName}")
            runCatching { link.close() }
            null
        }
    }

    private fun runTunnel() {
        var wire = config
        var preferBackup = false
        while (running) {
            val socket = DatagramSocket()
            try {
                socket.soTimeout = 1000
                socket.receiveBufferSize = 2 * 1024 * 1024
                socket.sendBufferSize = 2 * 1024 * 1024
                socket.connect(InetSocketAddress(InetAddress.getByName(wire.endpointHost), wire.endpointPort))
                udp = socket
                val handshake = WgHandshake(
                    WgKeys.raw(wire.privateKey),
                    WgKeys.raw(wire.peerKey),
                    wire.presharedKey?.let { WgKeys.raw(it) } ?: ByteArray(32)
                )
                send(handshake.initiation())
                val started = System.currentTimeMillis()
                var sentAt = started
                var live = false
                val inbound = ByteArray(4096)
                val incoming = DatagramPacket(inbound, inbound.size)
                val plain = ByteArray(4096)
                val keep = ByteArray(64)
                while (running) {
                    val now = System.currentTimeMillis()
                    if (!live && now - started > 20_000L) {
                        if (!preferBackup && backup != null) {
                            preferBackup = true
                            wire = backup
                            break
                        }
                        throw IllegalStateException("The WireGuard server did not answer.")
                    }
                    if (!live && now - sentAt > 2_000L) {
                        send(handshake.outbound())
                        sentAt = now
                    }
                    if (live && now - sentAt > 15_000L) {
                        val kept = synchronized(sendLock) { session?.sealInto(keep, 0, keep) ?: -1 }
                        if (kept > 0) send(keep, kept)
                        sentAt = now
                    }
                    incoming.setLength(inbound.size)
                    try {
                        socket.receive(incoming)
                    } catch (_: java.net.SocketTimeoutException) {
                        continue
                    }
                    val length = incoming.length
                    if (length <= 0) continue
                    when (inbound[0].toInt() and 0xff) {
                        2 -> if (!live && handshake.consumeResponse(inbound.copyOf(length))) {
                            session = handshake
                            live = true
                            sentAt = System.currentTimeMillis()
                            localIp = WgPackets.ipBytes(wire.address.substringBefore("/").substringBefore(",").trim())
                                ?: localIp
                            openProxy()
                            onReady(wire.label)
                            AppLog.info("VPN", "Mobile stream tunnel ready")
                        }
                        3 -> if (handshake.consumeCookie(inbound.copyOf(length), System.currentTimeMillis())) {
                            send(handshake.outbound())
                        }
                        4 -> {
                            val opened = session?.openInto(inbound, length, plain) ?: -1
                            if (opened > 0) onInner(plain, opened)
                        }
                    }
                }
            } catch (error: Exception) {
                if (!running) return
                if (!preferBackup && backup != null) {
                    preferBackup = true
                    wire = backup
                } else {
                    throw error
                }
            } finally {
                runCatching { socket.close() }
            }
        }
    }

    private fun openProxy() {
        if (proxy != null) return
        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress("127.0.0.1", 0))
        proxy = server
        proxyPort = server.localPort
        thread(name = "wg-proxy", isDaemon = true) {
            while (running) {
                val client = try {
                    server.accept()
                } catch (_: Exception) {
                    if (!running) break
                    continue
                }
                pool.execute { handleProxy(client) }
            }
        }
    }

    private fun handleProxy(client: Socket) {
        client.tcpNoDelay = true
        try {
            val input = client.getInputStream()
            val output = client.getOutputStream()
            val header = readHttpHeader(input) ?: return
            val first = header.lineSequence().firstOrNull().orEmpty()
            val parts = first.split(' ')
            if (parts.size < 2) return
            val target = if (parts[0].equals("CONNECT", ignoreCase = true)) {
                parts[1]
            } else {
                hostFromUrl(parts[1], header)
            } ?: return
            val host = target.substringBefore(':')
            val port = target.substringAfter(':', if (parts[0].equals("CONNECT", true)) "443" else "80")
                .toIntOrNull() ?: return
            val dest = resolve(host) ?: return
            val link = openTcp(dest, port) ?: return
            if (parts[0].equals("CONNECT", ignoreCase = true)) {
                output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                output.flush()
            } else {
                link.write(header.toByteArray())
            }
            val up = thread(name = "wg-up", isDaemon = true) {
                runCatching { copy(input, link) }
            }
            runCatching { copy(link, output) }
            up.join(1_000)
            link.close()
        } catch (_: Exception) {
        } finally {
            runCatching { client.close() }
        }
    }

    private fun resolve(host: String): ByteArray? {
        WgPackets.ipBytes(host)?.let { return it }
        val key = host.lowercase()
        val cached = dnsCache[key]
        val now = System.currentTimeMillis()
        if (cached != null && cached.until > now) return cached.ip.copyOf()
        val dns = config.dns.firstOrNull { WgPackets.ipBytes(it) != null } ?: "1.1.1.1"
        val dnsIp = WgPackets.ipBytes(dns) ?: return null
        val id = nextDns.getAndIncrement() and 0xffff
        val wait = DnsWait()
        dnsWaiters[id] = wait
        val query = WgPackets.dnsQuery(host, id)
        val srcPort = nextPort.getAndUpdate { if (it >= 60999) 41000 else it + 1 }
        val udpPacket = WgPackets.udp(localIp, dnsIp, srcPort, 53, query)
        sendInner(WgPackets.ipv4(localIp, dnsIp, 17, udpPacket, nextIpId.getAndIncrement()))
        val answer = wait.await(2_000)
        dnsWaiters.remove(id)
        if (answer != null) {
            dnsCache[key] = DnsHit(answer.copyOf(), now + 60_000L)
        } else {
            AppLog.info("VPN", "Tunnel DNS miss")
        }
        return answer
    }

    private fun openTcp(dest: ByteArray, port: Int): TcpLink? {
        val localPort = nextPort.getAndUpdate { if (it >= 60999) 41000 else it + 1 }
        val link = TcpLink(localPort, dest, port)
        sessions[localPort] = link
        AppLog.info("VPN", "Tunnel TCP SYN port=${localPort}")
        if (!link.connect()) {
            AppLog.info("VPN", "Tunnel TCP connect failed")
            sessions.remove(localPort)
            return null
        }
        return link
    }

    private fun onInner(packet: ByteArray, length: Int) {
        val ip = WgPackets.parseIpv4(packet, length) ?: return
        when (ip.protocol) {
            6 -> {
                val tcp = WgPackets.parseTcp(ip)
                if (tcp == null) {
                    AppLog.info("VPN", "Tunnel TCP parse failed len=${ip.payloadLength}")
                    return
                }
                if (tcp.flags and WgPackets.TCP_SYN != 0) {
                    AppLog.info(
                        "VPN",
                        "Tunnel TCP syn flags=${tcp.flags} shift=${tcp.windowShift} dst=${tcp.dstPort} known=${sessions.containsKey(tcp.dstPort)}"
                    )
                }
                sessions[tcp.dstPort]?.onPacket(tcp)
            }
            17 -> {
                val udpView = WgPackets.parseUdp(ip) ?: return
                if (udpView.srcPort != 53) return
                val payload = packet.copyOfRange(udpView.payloadOffset, udpView.payloadOffset + udpView.payloadLength)
                if (payload.size < 2) return
                val id = ((payload[0].toInt() and 0xff) shl 8) or (payload[1].toInt() and 0xff)
                val answers = WgPackets.dnsAnswers(payload, payload.size, id)
                dnsWaiters[id]?.complete(answers.firstOrNull())
            }
        }
    }

    private fun sendInner(packet: ByteArray) {
        val sealed = ByteArray(16 + packet.size + 16)
        val written = synchronized(sendLock) {
            session?.sealInto(packet, packet.size, sealed) ?: -1
        }
        if (written > 0) send(sealed, written)
    }

    private fun send(packet: ByteArray, length: Int = packet.size) {
        val socket = udp ?: return
        socket.send(DatagramPacket(packet, length))
    }

    private inner class TcpLink(
        private val localPort: Int,
        private val dest: ByteArray,
        private val destPort: Int
    ) : InputStream() {
        private val lock = Object()
        private val inbox = ByteRing(512 * 1024)
        private val pending = TreeMap<Long, ByteArray> { left, right ->
            (left - right).toInt()
        }
        private var seq = (System.nanoTime() and 0x7fffffff)
        private var ack = 0L
        private var connected = false
        private var closed = false
        private var eof = false
        private var finAt = -1L
        private var sndUna = seq
        private var sndWnd = 65535
        private var sndShift = 0
        private var scaleOk = false
        private var lastPeerAck = -1L
        private var lastAckAt = 0L
        private var lastPayloadAt = 0L
        private var dupAcks = 0
        private val outbound = ArrayDeque<OutSeg>()

        fun connect(): Boolean {
            val synSeq = seq
            sendFlags(WgPackets.TCP_SYN, ByteArray(0))
            seq = (seq + 1) and 0xffffffffL
            val deadline = System.currentTimeMillis() + 10_000
            var nextRetry = System.currentTimeMillis() + 500
            synchronized(lock) {
                while (!connected && !closed && System.currentTimeMillis() < deadline) {
                    lock.wait(200)
                    if (!connected && !closed && System.currentTimeMillis() >= nextRetry) {
                        val held = seq
                        seq = synSeq
                        sendFlags(WgPackets.TCP_SYN, ByteArray(0))
                        seq = held
                        nextRetry = System.currentTimeMillis() + 500
                    }
                }
                return connected && !closed
            }
        }

        fun write(data: ByteArray, offset: Int = 0, length: Int = data.size) {
            var at = offset
            val end = (offset + length).coerceAtMost(data.size)
            synchronized(lock) {
                while (at < end && !closed) {
                    retransmitDue()
                    val inflight = ((seq - sndUna) and 0xffffffffL).toInt()
                    val room = (sndWnd - inflight).coerceAtLeast(0)
                    if (room <= 0) {
                        lock.wait(200)
                        continue
                    }
                    val take = (end - at).coerceAtMost(MSS).coerceAtMost(room)
                    val chunk = data.copyOfRange(at, at + take)
                    sendFlags(WgPackets.TCP_PSH or WgPackets.TCP_ACK, chunk)
                    outbound.addLast(OutSeg(seq, chunk, System.currentTimeMillis(), 1))
                    seq = (seq + take) and 0xffffffffL
                    at += take
                }
            }
        }

        fun tick() {
            synchronized(lock) {
                if (!connected || closed) return
                if (System.currentTimeMillis() - lastAckAt < 400L) return
                sendAck()
            }
        }

        fun onPacket(tcp: TcpView) {
            synchronized(lock) {
                if (tcp.flags and WgPackets.TCP_RST != 0) {
                    closed = true
                    eof = true
                    lock.notifyAll()
                    return
                }
                if (tcp.flags and WgPackets.TCP_SYN != 0 && tcp.flags and WgPackets.TCP_ACK != 0) {
                    ack = (tcp.seq + 1) and 0xffffffffL
                    sndUna = seq
                    scaleOk = tcp.windowShift >= 0
                    sndShift = if (scaleOk) tcp.windowShift.coerceIn(0, 14) else 0
                    sndWnd = tcp.window.coerceAtLeast(MSS)
                    connected = true
                    AppLog.info("VPN", "Tunnel TCP SYN-ACK shift=${tcp.windowShift} window=${tcp.window}")
                    sendAck()
                    lock.notifyAll()
                }
                if (tcp.flags and WgPackets.TCP_ACK != 0) {
                    onPeerAck(
                        tcp.ack,
                        tcp.window,
                        tcp.payloadLength,
                        tcp.flags and WgPackets.TCP_SYN != 0
                    )
                }
                val idle = inbox.isEmpty()
                if (tcp.payloadLength > 0) {
                    acceptPayload(tcp, idle)
                }
                if (tcp.flags and WgPackets.TCP_FIN != 0) {
                    finAt = (tcp.seq + tcp.payloadLength) and 0xffffffffL
                    applyFin()
                }
            }
        }

        override fun read(): Int {
            val one = ByteArray(1)
            val got = read(one, 0, 1)
            return if (got <= 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            synchronized(lock) {
                while (inbox.isEmpty() && !eof && !closed) {
                    retransmitDue()
                    lock.wait(200)
                }
                if (inbox.isEmpty()) return -1
                val take = inbox.read(buffer, offset, length)
                sendAck()
                return take
            }
        }

        override fun close() {
            synchronized(lock) {
                if (!closed) {
                    sendFlags(WgPackets.TCP_FIN or WgPackets.TCP_ACK, ByteArray(0))
                    seq = (seq + 1) and 0xffffffffL
                }
                closed = true
                eof = true
                pending.clear()
                outbound.clear()
                lock.notifyAll()
            }
            sessions.remove(localPort)
        }

        private fun acceptPayload(tcp: TcpView, idle: Boolean) {
            var offset = tcp.payloadOffset
            var length = tcp.payloadLength
            var seqAt = tcp.seq
            if (seqBefore(seqAt, ack)) {
                val skip = ((ack - seqAt) and 0xffffffffL).toInt()
                if (skip >= length) {
                    sendAck()
                    return
                }
                offset += skip
                length -= skip
                seqAt = ack
            }
            if (seqAt == ack) {
                takeBytes(tcp.packet, offset, length)
                drainPending()
                applyFin()
                sendAck()
                lock.notifyAll()
                return
            }
            if (pending.size < 256 && inbox.free() > 0) {
                pending.putIfAbsent(seqAt, tcp.packet.copyOfRange(offset, offset + length))
            }
            sendAck()
        }

        private fun takeBytes(packet: ByteArray, offset: Int, length: Int) {
            val wrote = inbox.write(packet, offset, length)
            if (wrote > 0) {
                ack = (ack + wrote) and 0xffffffffL
                lastPayloadAt = System.currentTimeMillis()
                noteRx(wrote)
            }
        }

        private fun noteRx(wrote: Int) {
            val total = rxBytes.addAndGet(wrote.toLong())
            val now = System.currentTimeMillis()
            val previous = rxLoggedAt
            if (previous == 0L) {
                rxLoggedAt = now
                return
            }
            if (now - previous < 2_000L) return
            rxLoggedAt = now
            val gap = if (lastPayloadAt == 0L) 0L else now - lastPayloadAt
            AppLog.info(
                "VPN",
                "Tunnel rx bytes=${total} inbox=${inbox.size()} free=${inbox.free()} scale=${scaleOk} gapMs=${gap}"
            )
        }

        private fun drainPending() {
            while (true) {
                val exact = pending.remove(ack)
                if (exact != null) {
                    takeBytes(exact, 0, exact.size)
                    continue
                }
                val entry = pending.entries.firstOrNull { seqBefore(it.key, ack) } ?: break
                pending.remove(entry.key)
                val skip = ((ack - entry.key) and 0xffffffffL).toInt()
                if (skip < entry.value.size) {
                    takeBytes(entry.value, skip, entry.value.size - skip)
                }
            }
        }

        private fun applyFin() {
            if (finAt < 0L || finAt != ack || eof) return
            ack = (ack + 1) and 0xffffffffL
            eof = true
            sendAck()
            lock.notifyAll()
        }

        private fun onPeerAck(peerAck: Long, window: Int, payloadLength: Int, synPacket: Boolean) {
            val scaled = if (scaleOk && !synPacket) window shl sndShift else window
            sndWnd = scaled.coerceAtLeast(MSS)
            val duplicate = payloadLength == 0 && lastPeerAck == peerAck
            if (duplicate) {
                dupAcks += 1
            } else {
                dupAcks = 0
                lastPeerAck = peerAck
            }
            var advanced = false
            while (outbound.isNotEmpty()) {
                val first = outbound.first()
                val end = (first.seq + first.data.size) and 0xffffffffL
                if (seqAfter(end, peerAck)) break
                outbound.removeFirst()
                advanced = true
            }
            if (advanced) sndUna = peerAck
            if (dupAcks >= 3) retransmitFirst()
            if (advanced || window > 0) lock.notifyAll()
        }

        private fun retransmitDue() {
            val now = System.currentTimeMillis()
            val first = outbound.firstOrNull() ?: return
            val waitMs = (800L shl (first.tries - 1).coerceIn(0, 3)).coerceAtMost(4_000L)
            if (now - first.sentAt < waitMs) return
            retransmitFirst()
        }

        private fun retransmitFirst() {
            val first = outbound.firstOrNull() ?: return
            if (first.tries >= 8) {
                closed = true
                eof = true
                outbound.clear()
                lock.notifyAll()
                return
            }
            val held = seq
            seq = first.seq
            sendFlags(WgPackets.TCP_PSH or WgPackets.TCP_ACK, first.data)
            seq = held
            first.sentAt = System.currentTimeMillis()
            first.tries += 1
            dupAcks = 0
        }

        private fun sendAck() {
            sendFlags(WgPackets.TCP_ACK, ByteArray(0))
        }

        private fun sendFlags(flags: Int, payload: ByteArray) {
            val syn = flags and WgPackets.TCP_SYN != 0
            val raw = inbox.free().coerceAtLeast(0)
            val window = if (!syn && scaleOk) {
                (raw shr RCV_SHIFT).coerceIn(0, 65535)
            } else {
                raw.coerceIn(0, 65535)
            }
            val tcp = WgPackets.tcp(
                localIp,
                dest,
                localPort,
                destPort,
                seq,
                ack,
                flags,
                window,
                payload,
                if (syn) RCV_SHIFT else -1,
                if (syn) MSS else -1
            )
            sendInner(WgPackets.ipv4(localIp, dest, 6, tcp, nextIpId.getAndIncrement()))
            lastAckAt = System.currentTimeMillis()
        }
    }

    private class OutSeg(
        val seq: Long,
        val data: ByteArray,
        var sentAt: Long,
        var tries: Int
    )

    private class DnsWait {
        private val done = CountDownLatch(1)
        @Volatile private var answer: ByteArray? = null
        fun complete(value: ByteArray?) {
            answer = value
            done.countDown()
        }
        fun await(timeoutMs: Long): ByteArray? {
            done.await(timeoutMs, TimeUnit.MILLISECONDS)
            return answer
        }
    }

    private class DnsHit(val ip: ByteArray, val until: Long)

    companion object {
        private const val MSS = 1200
        private const val RCV_SHIFT = 3

        private fun seqBefore(left: Long, right: Long): Boolean = (left - right).toInt() < 0

        private fun seqAfter(left: Long, right: Long): Boolean = (left - right).toInt() > 0

        private fun readHttpHeader(input: InputStream): String? {
            val out = StringBuilder()
            var last = 0
            while (out.length < 16_384) {
                val next = input.read()
                if (next < 0) return if (out.isEmpty()) null else out.toString()
                out.append(next.toChar())
                if (last == '\r'.code && next == '\n'.code && out.endsWith("\r\n\r\n")) return out.toString()
                last = next
            }
            return null
        }

        private fun hostFromUrl(url: String, header: String): String? {
            if (url.startsWith("http://") || url.startsWith("https://")) {
                val host = runCatching { java.net.URI(url).host }.getOrNull() ?: return null
                val port = runCatching { java.net.URI(url).port }.getOrDefault(-1)
                return if (port > 0) "$host:$port" else host
            }
            val line = header.lineSequence().firstOrNull { it.startsWith("Host:", ignoreCase = true) } ?: return null
            return line.substringAfter(':').trim()
        }

        private fun copy(input: InputStream, link: TcpLink) {
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val got = input.read(buffer)
                if (got < 0) break
                if (got > 0) link.write(buffer, 0, got)
            }
        }

        private fun copy(link: TcpLink, output: OutputStream) {
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val got = link.read(buffer, 0, buffer.size)
                if (got < 0) break
                if (got > 0) {
                    output.write(buffer, 0, got)
                    output.flush()
                }
            }
        }
    }
}

class TunnelHttp(
    private val link: InputStream,
    val header: String
) : InputStream() {
    val code: Int = header.lineSequence().firstOrNull()
        ?.split(' ')
        ?.getOrNull(1)
        ?.toIntOrNull()
        ?: 0
    val location: String? = header.lineSequence()
        .firstOrNull { it.startsWith("Location:", ignoreCase = true) }
        ?.substringAfter(':')
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
    private val chunked = header.lineSequence().any {
        it.startsWith("Transfer-Encoding:", ignoreCase = true) && it.contains("chunked", ignoreCase = true)
    }
    private val body = if (chunked) ChunkedInput(link) else link

    override fun read(): Int = body.read()
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = body.read(buffer, offset, length)
    override fun close() {
        runCatching { body.close() }
        if (body !== link) runCatching { link.close() }
    }
}

private class ChunkedInput(private val source: InputStream) : InputStream() {
    private var left = 0
    private var done = false

    override fun read(): Int {
        val one = ByteArray(1)
        val got = read(one, 0, 1)
        return if (got <= 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (done) return -1
        if (left <= 0 && !nextChunk()) return -1
        val take = length.coerceAtMost(left)
        val got = source.read(buffer, offset, take)
        if (got <= 0) {
            done = true
            return -1
        }
        left -= got
        if (left == 0) {
            source.read()
            source.read()
        }
        return got
    }

    private fun nextChunk(): Boolean {
        val line = StringBuilder()
        while (line.length < 32) {
            val next = source.read()
            if (next < 0) {
                done = true
                return false
            }
            if (next == '\n'.code) break
            if (next != '\r'.code) line.append(next.toChar())
        }
        val size = line.toString().substringBefore(';').trim().toIntOrNull(16) ?: 0
        if (size <= 0) {
            done = true
            return false
        }
        left = size
        return true
    }
}

internal class ByteRing(private val capacity: Int) {
    private val buf = ByteArray(capacity)
    private var head = 0
    private var size = 0

    fun size(): Int = size
    fun isEmpty(): Boolean = size == 0
    fun free(): Int = capacity - size

    fun write(src: ByteArray, offset: Int, length: Int): Int {
        val take = length.coerceAtMost(free()).coerceAtMost(src.size - offset)
        if (take <= 0) return 0
        var written = 0
        var at = offset
        while (written < take) {
            val slot = (head + size) % capacity
            val chunk = (capacity - slot).coerceAtMost(take - written)
            src.copyInto(buf, slot, at, at + chunk)
            size += chunk
            written += chunk
            at += chunk
        }
        return take
    }

    fun read(dst: ByteArray, offset: Int, length: Int): Int {
        val take = length.coerceAtMost(size).coerceAtMost(dst.size - offset)
        if (take <= 0) return 0
        var read = 0
        var at = offset
        while (read < take) {
            val chunk = (capacity - head).coerceAtMost(take - read)
            buf.copyInto(dst, at, head, head + chunk)
            head = (head + chunk) % capacity
            size -= chunk
            read += chunk
            at += chunk
        }
        return take
    }
}
