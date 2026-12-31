package com.olympus.iptv.playlist

import org.junit.Assert.assertEquals
import org.junit.Test

class FirstByteStoreTest {
    @Test
    fun unknownChannelKeepsTheDefaultWalkDelay() {
        assertEquals(12_000L, FirstByteStore.walkDelayMs(null))
    }

    @Test
    fun learnedStartMovesTheWalkDelayInsideTheBounds() {
        assertEquals(8_000L, FirstByteStore.walkDelayMs(1_000))
        assertEquals(10_000L, FirstByteStore.walkDelayMs(5_000))
        assertEquals(20_000L, FirstByteStore.walkDelayMs(15_000))
    }
}
