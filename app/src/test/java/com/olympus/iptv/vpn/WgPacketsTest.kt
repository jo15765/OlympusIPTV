package com.olympus.iptv.vpn

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WgPacketsTest {
    @Test
    fun ipv4AndTcpRoundTrip() {
        val src = WgPackets.ipBytes("10.8.0.2")!!
        val dst = WgPackets.ipBytes("1.1.1.1")!!
        val tcp = WgPackets.tcp(src, dst, 41000, 443, 1000, 0, WgPackets.TCP_SYN, 65535)
        val packet = WgPackets.ipv4(src, dst, 6, tcp, 7)
        val ip = WgPackets.parseIpv4(packet)
        assertNotNull(ip)
        val parsed = WgPackets.parseTcp(ip!!)
        assertNotNull(parsed)
        assertEquals(41000, parsed!!.srcPort)
        assertEquals(443, parsed.dstPort)
        assertEquals(WgPackets.TCP_SYN, parsed.flags and WgPackets.TCP_SYN)
        assertEquals(0, WgPackets.checksum(packet, 0, 20))
    }

    @Test
    fun synWithWindowScaleRoundTrip() {
        val src = WgPackets.ipBytes("10.8.0.2")!!
        val dst = WgPackets.ipBytes("1.1.1.1")!!
        val tcp = WgPackets.tcp(src, dst, 41000, 80, 1000, 0, WgPackets.TCP_SYN, 65535, windowShift = 3)
        assertEquals(24, tcp.size)
        val packet = WgPackets.ipv4(src, dst, 6, tcp, 8)
        val parsed = WgPackets.parseTcp(WgPackets.parseIpv4(packet)!!)
        assertNotNull(parsed)
        assertEquals(3, parsed!!.windowShift)
        assertEquals(65535, parsed.window)
        assertEquals(0, WgPackets.checksum(packet, 0, 20))
    }

    @Test
    fun synWithMssAndWindowScaleRoundTrip() {
        val src = WgPackets.ipBytes("10.8.0.2")!!
        val dst = WgPackets.ipBytes("1.1.1.1")!!
        val tcp = WgPackets.tcp(
            src, dst, 41000, 80, 1000, 0, WgPackets.TCP_SYN, 65535,
            windowShift = 3,
            mss = 1200
        )
        assertEquals(28, tcp.size)
        val packet = WgPackets.ipv4(src, dst, 6, tcp, 8)
        val parsed = WgPackets.parseTcp(WgPackets.parseIpv4(packet)!!)
        assertNotNull(parsed)
        assertEquals(3, parsed!!.windowShift)
        assertEquals(65535, parsed.window)
        assertEquals(0, WgPackets.checksum(packet, 0, 20))
    }

    @Test
    fun synWithWindowScaleHasValidTcpChecksum() {
        val src = WgPackets.ipBytes("10.8.0.2")!!
        val dst = WgPackets.ipBytes("1.1.1.1")!!
        val tcp = WgPackets.tcp(src, dst, 41000, 80, 1000, 0, WgPackets.TCP_SYN, 65535, windowShift = 3)
        val pseudo = ByteArray(12 + tcp.size)
        src.copyInto(pseudo, 0)
        dst.copyInto(pseudo, 4)
        pseudo[9] = 6
        pseudo[10] = (tcp.size ushr 8).toByte()
        pseudo[11] = tcp.size.toByte()
        tcp.copyInto(pseudo, 12)
        val sum = WgPackets.checksum(pseudo, 0, pseudo.size)
        assertTrue(sum == 0 || sum == 0xffff)
    }

    @Test
    fun dnsQueryAndAnswer() {
        val query = WgPackets.dnsQuery("example.com", 42)
        assertEquals(42, ((query[0].toInt() and 0xff) shl 8) or (query[1].toInt() and 0xff))
        val answer = query.copyOf(query.size + 16)
        answer[2] = 0x81.toByte()
        answer[3] = 0x80.toByte()
        answer[7] = 1
        var at = query.size
        answer[at++] = 0xc0.toByte()
        answer[at++] = 0x0c
        answer[at++] = 0
        answer[at++] = 1
        answer[at++] = 0
        answer[at++] = 1
        answer[at++] = 0
        answer[at++] = 0
        answer[at++] = 0
        answer[at++] = 60
        answer[at++] = 0
        answer[at++] = 4
        answer[at++] = 1
        answer[at++] = 2
        answer[at++] = 3
        answer[at] = 4
        val found = WgPackets.dnsAnswers(answer, answer.size, 42)
        assertEquals(1, found.size)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), found[0])
        assertTrue(WgPackets.dnsAnswers(answer, answer.size, 7).isEmpty())
    }
}
