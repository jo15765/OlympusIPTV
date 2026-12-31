package com.olympus.iptv.ui.browse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideLookaheadTest {
    @Test
    fun tvLooksFurtherThanTheOldFourRows() {
        assertTrue(GuideLookahead.ON_SCREEN_AHEAD_TV > 4)
        assertTrue(GuideLookahead.BACKGROUND_AHEAD_TV > GuideLookahead.ON_SCREEN_AHEAD_TV)
        assertEquals(34, GuideLookahead.endIndex(lastVisible = 10, size = 200, ahead = 24))
    }

    @Test
    fun backgroundSliceStartsAfterTheVisibleRows() {
        assertEquals(11..90, GuideLookahead.slice(size = 200, from = 11, count = 80))
        assertEquals(IntRange.EMPTY, GuideLookahead.slice(size = 10, from = 10, count = 80))
        assertEquals(8..9, GuideLookahead.slice(size = 10, from = 8, count = 80))
    }

    @Test
    fun emptyGuideHasNoWindow() {
        assertEquals(-1, GuideLookahead.endIndex(lastVisible = 0, size = 0, ahead = 24))
    }

    @Test
    fun phoneLooksAsFarAheadAsTv() {
        assertEquals(80, GuideLookahead.PREFETCH_PHONE)
        assertEquals(80, GuideLookahead.BACKGROUND_AHEAD_PHONE)
        assertEquals(80, GuideLookahead.CACHED_FILL)
        assertEquals(80, GuideLookahead.scheduleCount(touchPrimary = true, phoneLive = true))
    }
}
