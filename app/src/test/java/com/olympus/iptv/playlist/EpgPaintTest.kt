package com.olympus.iptv.playlist

import org.junit.Assert.assertEquals
import org.junit.Test

class EpgPaintTest {
    @Test
    fun firstPaintReadsTwoHoursBackAndEightHoursAhead() {
        val now = 1_700_000_000_000L
        assertEquals(now - 2L * 60L * 60L * 1000L, EpgPaint.fromMs(now))
        assertEquals(now + 8L * 60L * 60L * 1000L, EpgPaint.toMs(now))
    }
}
