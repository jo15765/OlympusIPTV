package com.olympus.iptv.playlist

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShelfGuideTest {
    @Test
    fun aRepeatedGuideFileStopsTheShelf() {
        assertTrue(shelfRepeatedFile(delivered = 5000, requested = 40, newIds = 0))
    }

    @Test
    fun aLargeFileWithNewChannelsKeepsGoing() {
        assertFalse(shelfRepeatedFile(delivered = 5000, requested = 40, newIds = 120))
    }

    @Test
    fun aNormalBatchDoesNotStopTheShelf() {
        assertFalse(shelfRepeatedFile(delivered = 40, requested = 40, newIds = 40))
        assertFalse(shelfRepeatedFile(delivered = 0, requested = 40, newIds = 0))
    }

    @Test
    fun anEmptyGuideAnswerIsRememberedForTheIdsThatWereAsked() {
        val quiet = unansweredGuideIds(listOf("191000", "35094"), emptySet()).toSet()
        assertTrue(guideMissCovers("191000", "35094", quiet))
        assertFalse(guideMissCovers("191001", "35095", quiet))
    }

    @Test
    fun aReturnedGuideIdKeepsThatChannelEligible() {
        val quiet = unansweredGuideIds(listOf("191000", "35088"), setOf("35088")).toSet()
        assertFalse(quiet.contains("35088"))
        assertFalse(guideMissCovers("191000", "35088", quiet))
    }

    @Test
    fun aSavedEmptyIdStaysSkippedOnTheNextRead() {
        val saved = setOf("28990", "35094")
        assertTrue(guideMissCovers("28990", null, saved))
        assertTrue(guideMissCovers("35094", "35094", saved))
        assertFalse(guideMissCovers("35088", "35088", saved))
    }
}
