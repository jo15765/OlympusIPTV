package com.olympus.iptv.playlist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostRouteTest {
    @Test
    fun privateHostsStayOnTheLan() {
        assertTrue(HostRoute.isPrivateHost("192.168.1.20"))
        assertTrue(HostRoute.isPrivateHost("10.0.0.8"))
        assertTrue(HostRoute.isPrivateHost("172.16.4.2"))
        assertFalse(HostRoute.isPrivateHost("stream-me-services.getjohnathan.com"))
        assertFalse(HostRoute.isPrivateHost("8.8.8.8"))
    }

    @Test
    fun rewriteSwapsOnlyTheHost() {
        assertEquals(
            "http://192.168.1.20/live/user/pass/1.ts",
            HostRoute.replaceHost("http://example.test/live/user/pass/1.ts", "192.168.1.20")
        )
    }
}
