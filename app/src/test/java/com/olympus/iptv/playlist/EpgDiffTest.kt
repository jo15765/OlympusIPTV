package com.olympus.iptv.playlist

import com.olympus.iptv.data.EpgProgram
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EpgDiffTest {
    @Test
    fun sameListingIgnoresUnchangedRows() {
        val now = 1_000_000L
        val rows = listOf(
            EpgProgram("News", now - 60_000L, now + 60_000L),
            EpgProgram("Later", now + 60_000L, now + 40L * 60L * 1000L)
        )
        assertTrue(EpgDiff.same(rows, rows.map { it.copy() }))
        assertFalse(EpgDiff.same(rows, rows.dropLast(1)))
    }

    @Test
    fun coversNowAndTheNextHalfHour() {
        val now = 1_000_000L
        val covered = listOf(
            EpgProgram("News", now - 60_000L, now + 10L * 60L * 1000L),
            EpgProgram("Later", now + 10L * 60L * 1000L, now + 40L * 60L * 1000L)
        )
        val short = listOf(EpgProgram("News", now - 60_000L, now + 5L * 60L * 1000L))
        assertTrue(EpgDiff.coversNow(covered, now))
        assertFalse(EpgDiff.coversNow(short, now))
    }
}
