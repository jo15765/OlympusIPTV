package com.olympus.iptv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackProfileTest {
    @Test
    fun shieldStartsOnTheBuiltInPlayer() {
        val profile = PlaybackProfile.id("NVIDIA", "SHIELD Android TV", "mdarcy", "mdarcy")
        assertEquals(PlaybackProfile.SHIELD, profile)
        assertEquals(PlayerEngine.BUILTIN, PlaybackProfile.defaultEngine(profile))
    }

    @Test
    fun onn4kProUsesStreamlink() {
        val profile = PlaybackProfile.id("onn", "onn. Streaming Device 4K pro", "SNA", "jarvis")
        assertEquals(PlaybackProfile.ONN, profile)
        assertEquals(PlayerEngine.STREAMLINK, PlaybackProfile.defaultEngine(profile))
    }

    @Test
    fun otherBoxesStayUnprofiled() {
        assertNull(PlaybackProfile.id("Google", "Chromecast", "sabrina", "sabrina"))
        assertEquals(PlayerEngine.BUILTIN, PlaybackProfile.defaultEngine(null))
    }
}
