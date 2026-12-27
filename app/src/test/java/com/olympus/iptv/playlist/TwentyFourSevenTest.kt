package com.olympus.iptv.playlist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TwentyFourSevenTest {
    @Test
    fun detectsAllCommon247Formats() {
        assertTrue(TwentyFourSeven.is247("24/7: The Office"))
        assertTrue(TwentyFourSeven.is247("USA | 24/7 Shows"))
        assertTrue(TwentyFourSeven.is247("24-7 Movies"))
        assertTrue(TwentyFourSeven.is247("24x7 Sitcoms"))
        assertTrue(TwentyFourSeven.is247("Friends 24/7"))
        assertFalse(TwentyFourSeven.is247("ESPN 2"))
        assertFalse(TwentyFourSeven.is247("Channel 124/70"))
    }

    @Test
    fun listingTitleDrops247AndKeepsTheShowName() {
        assertEquals("The Office", TwentyFourSeven.listingTitle("24/7: The Office"))
        assertEquals("EN | Young Sheldon", TwentyFourSeven.listingTitle("EN 24/7 | Young Sheldon"))
        assertEquals("EN: 'Allo 'Allo!", TwentyFourSeven.listingTitle("EN 24/7: 'Allo 'Allo!"))
        assertEquals("Fite TV HD", TwentyFourSeven.listingTitle("Fite TV 24/7 HD"))
        assertEquals("Friends", TwentyFourSeven.listingTitle("Friends 24/7"))
        assertEquals("USA | CBS News", TwentyFourSeven.listingTitle("USA | CBS News 24/7"))
        assertEquals("XMAS VEVO MUSIC", TwentyFourSeven.listingTitle("XMAS VEVO MUSIC"))
        assertEquals("ESPN 2", TwentyFourSeven.listingTitle("ESPN 2"))
    }

    @Test
    fun fallbackAppliesOnlyTo247ChannelsWithoutEpg() {
        val missing = com.olympus.iptv.data.Channel(
            id = "1",
            name = "EN 24/7 | Young Sheldon",
            streamUrl = "",
            groupTitle = "24/7 Shows"
        )
        val regular = missing.copy(id = "2", name = "ESPN 2", groupTitle = "Sports")
        val fallback = TwentyFourSeven.withFallback(missing, com.olympus.iptv.data.EpgNowNext())
        assertEquals("EN | Young Sheldon", fallback.now?.title)
        assertTrue(fallback.hasReadyListing())
        val kept = TwentyFourSeven.withFallback(regular, com.olympus.iptv.data.EpgNowNext())
        assertFalse(kept.hasReadyListing())
        val real = com.olympus.iptv.data.EpgNowNext(
            now = com.olympus.iptv.data.EpgProgram("Real Listing", 1L, 2L)
        )
        assertEquals("Real Listing", TwentyFourSeven.withFallback(missing, real).now?.title)
        assertEquals(
            "EN | Young Sheldon",
            TwentyFourSeven.displayTitle(missing, "EN 24/7 | Young Sheldon")
        )
        assertEquals("Real Listing", TwentyFourSeven.displayTitle(missing, "Real Listing"))
        assertEquals("Young Sheldon", TwentyFourSeven.displayTitle(missing, "Young Sheldon"))
        assertEquals("No Game Today", TwentyFourSeven.displayTitle(regular, "No Game Today"))
    }

    @Test
    fun alphabetizesByActualChannelNameNot247Prefix() {
        val raw = listOf(
            "24/7: Seinfeld",
            "USA | 24/7 - Alf",
            "[24/7] Cheers",
            "Friends 24/7",
            "US: 24/7 Breaking Bad",
            "24-7 Dexter",
            "24x7 | Family Guy"
        )
        val sorted = raw.sortedBy { TwentyFourSeven.sortKey(it) }
        assertEquals(
            listOf(
                "USA | 24/7 - Alf",
                "US: 24/7 Breaking Bad",
                "[24/7] Cheers",
                "24-7 Dexter",
                "24x7 | Family Guy",
                "Friends 24/7",
                "24/7: Seinfeld"
            ),
            sorted
        )
    }
}
