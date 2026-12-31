package com.olympus.iptv.vpn

internal object WgPackets {
    const val TCP_FIN = 0x01
    const val TCP_SYN = 0x02
    const val TCP_RST = 0x04
    const val TCP_PSH = 0x08
    const val TCP_ACK = 0x10

    fun ipv4(
        src: ByteArray,
        dst: ByteArray,
        protocol: Int,
        payload: ByteArray,
        id: Int
    ): ByteArray {
        val packet = ByteArray(20 + payload.size)
        packet[0] = 0x45
        packet[1] = 0
        put16(packet, 2, packet.size)
        put16(packet, 4, id and 0xffff)
        put16(packet, 6, 0x4000)
        packet[8] = 64
        packet[9] = protocol.toByte()
        src.copyInto(packet, 12)
        dst.copyInto(packet, 16)
        payload.copyInto(packet, 20)
        put16(packet, 10, checksum(packet, 0, 20))
        return packet
    }

    fun tcp(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        seq: Long,
        ack: Long,
        flags: Int,
        window: Int,
        payload: ByteArray = ByteArray(0),
        windowShift: Int = -1,
        mss: Int = -1
    ): ByteArray {
        val optionBytes = when {
            mss > 0 && windowShift >= 0 -> 8
            windowShift >= 0 || mss > 0 -> 4
            else -> 0
        }
        val header = ByteArray(20 + optionBytes + payload.size)
        put16(header, 0, srcPort)
        put16(header, 2, dstPort)
        put32(header, 4, seq)
        put32(header, 8, ack)
        header[12] = (((20 + optionBytes) / 4) shl 4).toByte()
        header[13] = flags.toByte()
        put16(header, 14, window)
        if (mss > 0 && windowShift >= 0) {
            header[20] = 2
            header[21] = 4
            put16(header, 22, mss.coerceIn(536, 1460))
            header[24] = 3
            header[25] = 3
            header[26] = windowShift.coerceIn(0, 14).toByte()
            header[27] = 0
        } else if (windowShift >= 0) {
            header[20] = 3
            header[21] = 3
            header[22] = windowShift.coerceIn(0, 14).toByte()
            header[23] = 0
        } else if (mss > 0) {
            header[20] = 2
            header[21] = 4
            put16(header, 22, mss.coerceIn(536, 1460))
        }
        payload.copyInto(header, 20 + optionBytes)
        put16(header, 16, tcpChecksum(srcIp, dstIp, header))
        return header
    }

    fun udp(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        payload: ByteArray
    ): ByteArray {
        val header = ByteArray(8 + payload.size)
        put16(header, 0, srcPort)
        put16(header, 2, dstPort)
        put16(header, 4, header.size)
        payload.copyInto(header, 8)
        put16(header, 6, udpChecksum(srcIp, dstIp, header))
        return header
    }

    fun parseIpv4(packet: ByteArray, length: Int = packet.size): IpView? {
        if (length < 20) return null
        if ((packet[0].toInt() ushr 4) != 4) return null
        val header = (packet[0].toInt() and 0x0f) * 4
        if (header < 20 || length < header) return null
        val total = read16(packet, 2).coerceAtMost(length)
        if (total < header) return null
        return IpView(
            protocol = packet[9].toInt() and 0xff,
            src = packet.copyOfRange(12, 16),
            dst = packet.copyOfRange(16, 20),
            payloadOffset = header,
            payloadLength = total - header,
            packet = packet
        )
    }

    fun parseTcp(view: IpView): TcpView? {
        if (view.protocol != 6 || view.payloadLength < 20) return null
        val at = view.payloadOffset
        val packet = view.packet
        val header = ((packet[at + 12].toInt() ushr 4) and 0x0f) * 4
        if (header < 20 || view.payloadLength < header) return null
        return TcpView(
            srcPort = read16(packet, at),
            dstPort = read16(packet, at + 2),
            seq = read32(packet, at + 4),
            ack = read32(packet, at + 8),
            flags = packet[at + 13].toInt() and 0xff,
            window = read16(packet, at + 14),
            payloadOffset = at + header,
            payloadLength = view.payloadLength - header,
            packet = packet,
            windowShift = windowShift(packet, at, header)
        )
    }

    fun parseUdp(view: IpView): UdpView? {
        if (view.protocol != 17 || view.payloadLength < 8) return null
        val at = view.payloadOffset
        val packet = view.packet
        val size = read16(packet, at + 4).coerceAtMost(view.payloadLength)
        if (size < 8) return null
        return UdpView(
            srcPort = read16(packet, at),
            dstPort = read16(packet, at + 2),
            payloadOffset = at + 8,
            payloadLength = size - 8,
            packet = packet
        )
    }

    fun dnsQuery(host: String, id: Int): ByteArray {
        val labels = host.trim('.').split('.').filter { it.isNotBlank() }
        val nameSize = labels.sumOf { it.length + 1 } + 1
        val out = ByteArray(12 + nameSize + 4)
        put16(out, 0, id)
        put16(out, 2, 0x0100)
        put16(out, 4, 1)
        var at = 12
        for (label in labels) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out[at++] = bytes.size.toByte()
            bytes.copyInto(out, at)
            at += bytes.size
        }
        out[at++] = 0
        put16(out, at, 1)
        put16(out, at + 2, 1)
        return out
    }

    fun dnsAnswers(packet: ByteArray, length: Int, id: Int): List<ByteArray> {
        if (length < 12 || read16(packet, 0) != id) return emptyList()
        val questions = read16(packet, 4)
        val answers = read16(packet, 6)
        var at = 12
        repeat(questions) {
            at = skipName(packet, length, at) ?: return emptyList()
            at += 4
            if (at > length) return emptyList()
        }
        val found = ArrayList<ByteArray>()
        repeat(answers) {
            at = skipName(packet, length, at) ?: return found
            if (at + 10 > length) return found
            val type = read16(packet, at)
            val size = read16(packet, at + 8)
            at += 10
            if (at + size > length) return found
            if (type == 1 && size == 4) found.add(packet.copyOfRange(at, at + 4))
            at += size
        }
        return found
    }

    fun ipBytes(text: String): ByteArray? {
        val parts = text.substringBefore("%").trim().split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (index in 0 until 4) {
            val value = parts[index].toIntOrNull() ?: return null
            if (value !in 0..255) return null
            out[index] = value.toByte()
        }
        return out
    }

    fun ipText(bytes: ByteArray): String =
        bytes.joinToString(".") { (it.toInt() and 0xff).toString() }

    private fun skipName(packet: ByteArray, length: Int, start: Int): Int? {
        var at = start
        while (at < length) {
            val size = packet[at].toInt() and 0xff
            if (size == 0) return at + 1
            if (size and 0xc0 == 0xc0) return if (at + 1 < length) at + 2 else null
            at += 1 + size
        }
        return null
    }

    private fun tcpChecksum(src: ByteArray, dst: ByteArray, tcp: ByteArray): Int {
        val pseudo = ByteArray(12 + tcp.size)
        src.copyInto(pseudo, 0)
        dst.copyInto(pseudo, 4)
        pseudo[9] = 6
        put16(pseudo, 10, tcp.size)
        tcp.copyInto(pseudo, 12)
        return checksum(pseudo, 0, pseudo.size)
    }

    private fun udpChecksum(src: ByteArray, dst: ByteArray, udp: ByteArray): Int {
        val pseudo = ByteArray(12 + udp.size)
        src.copyInto(pseudo, 0)
        dst.copyInto(pseudo, 4)
        pseudo[9] = 17
        put16(pseudo, 10, udp.size)
        udp.copyInto(pseudo, 12)
        val sum = checksum(pseudo, 0, pseudo.size)
        return if (sum == 0) 0xffff else sum
    }

    internal fun checksum(data: ByteArray, offset: Int, length: Int): Int {
        var sum = 0
        var at = offset
        val end = offset + length
        while (at + 1 < end) {
            sum += read16(data, at)
            at += 2
        }
        if (at < end) sum += (data[at].toInt() and 0xff) shl 8
        while (sum ushr 16 != 0) sum = (sum and 0xffff) + (sum ushr 16)
        return sum.inv() and 0xffff
    }

    private fun put16(packet: ByteArray, offset: Int, value: Int) {
        packet[offset] = (value ushr 8).toByte()
        packet[offset + 1] = value.toByte()
    }

    private fun put32(packet: ByteArray, offset: Int, value: Long) {
        packet[offset] = (value ushr 24).toByte()
        packet[offset + 1] = (value ushr 16).toByte()
        packet[offset + 2] = (value ushr 8).toByte()
        packet[offset + 3] = value.toByte()
    }

    private fun windowShift(packet: ByteArray, at: Int, header: Int): Int {
        if (header <= 20) return -1
        var opt = at + 20
        val end = at + header
        while (opt < end) {
            val kind = packet[opt].toInt() and 0xff
            if (kind == 0) break
            if (kind == 1) {
                opt += 1
                continue
            }
            if (opt + 1 >= end) break
            val len = packet[opt + 1].toInt() and 0xff
            if (len < 2 || opt + len > end) break
            if (kind == 3 && len == 3) return packet[opt + 2].toInt() and 0xff
            opt += len
        }
        return -1
    }

    private fun read16(packet: ByteArray, offset: Int): Int =
        ((packet[offset].toInt() and 0xff) shl 8) or (packet[offset + 1].toInt() and 0xff)

    private fun read32(packet: ByteArray, offset: Int): Long =
        ((packet[offset].toLong() and 0xff) shl 24) or
            ((packet[offset + 1].toLong() and 0xff) shl 16) or
            ((packet[offset + 2].toLong() and 0xff) shl 8) or
            (packet[offset + 3].toLong() and 0xff)
}

internal class IpView(
    val protocol: Int,
    val src: ByteArray,
    val dst: ByteArray,
    val payloadOffset: Int,
    val payloadLength: Int,
    val packet: ByteArray
)

internal class TcpView(
    val srcPort: Int,
    val dstPort: Int,
    val seq: Long,
    val ack: Long,
    val flags: Int,
    val window: Int = 65535,
    val payloadOffset: Int,
    val payloadLength: Int,
    val packet: ByteArray,
    val windowShift: Int = -1
)

internal class UdpView(
    val srcPort: Int,
    val dstPort: Int,
    val payloadOffset: Int,
    val payloadLength: Int,
    val packet: ByteArray
)
