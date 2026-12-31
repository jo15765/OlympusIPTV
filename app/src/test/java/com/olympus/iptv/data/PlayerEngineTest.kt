package com.olympus.iptv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PlayerEngineTest {
    @Test
    fun blankAndUnknownStartOnBuiltIn() {
        assertEquals(PlayerEngine.BUILTIN, PlayerEngine.normalize(null))
        assertEquals(PlayerEngine.BUILTIN, PlayerEngine.normalize(""))
        assertEquals(PlayerEngine.BUILTIN, PlayerEngine.normalize("other"))
        assertFalse(PlayerEngine.isVlc(null))
    }

    @Test
    fun savedChoicesStaySelectable() {
        assertEquals(PlayerEngine.VLC, PlayerEngine.normalize("vlc"))
        assertEquals(PlayerEngine.BUILTIN, PlayerEngine.normalize("builtin"))
        assertEquals(PlayerEngine.STREAMLINK, PlayerEngine.normalize("streamlink"))
        assertEquals(PlayerEngine.FFMPEG, PlayerEngine.normalize("ffmpeg"))
    }
}
