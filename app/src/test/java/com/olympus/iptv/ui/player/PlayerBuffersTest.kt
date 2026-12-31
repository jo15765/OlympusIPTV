package com.olympus.iptv.ui.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerBuffersTest {
    @Test
    fun rawLiveUrlAcceptsTsAndDispatcharrProxy() {
        assertTrue(PlayerBuffers.isRawLiveUrl("http://example.test/live/user/pass/273978.ts"))
        assertTrue(
            PlayerBuffers.isRawLiveUrl(
                "http://example.test/proxy/ts/stream/11111111-2222-3333-4444-555555555555"
            )
        )
        assertTrue(
            PlayerBuffers.isRawLiveUrl(
                "http://example.test/proxy/ts/stream/11111111-2222-3333-4444-555555555555?behind_seconds=12"
            )
        )
        assertFalse(PlayerBuffers.isRawLiveUrl("http://example.test/live/user/pass/273978.m3u8"))
    }
}
