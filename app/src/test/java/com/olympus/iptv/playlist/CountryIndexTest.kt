package com.olympus.iptv.playlist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CountryIndexTest {
    @Test
    fun usLocalStateCodesAreUnitedStates() {
        assertEquals("us", CountryIndex.idFor("AL | Birmingham | ABC 13"))
        assertEquals("us", CountryIndex.idFor("CA | Los Angeles | NBC 4"))
        assertEquals("us", CountryIndex.idFor("IN | Indianapolis | CBS 8"))
        assertEquals("us", CountryIndex.idFor("PA | Philadelphia | FOX 29"))
        assertEquals("us", CountryIndex.idFor("GA | Atlanta | FOX 5 WAGA"))
    }

    @Test
    fun realCountryGroupsStillResolve() {
        assertEquals("gb", CountryIndex.idFor("UK | News"))
        assertEquals("us", CountryIndex.idFor("US | Entertainment"))
        assertEquals("al", CountryIndex.idFor("Albania"))
        assertNull(CountryIndex.idFor("Local ABC"))
        assertNull(CountryIndex.idFor("Entertainment"))
    }

    @Test
    fun usLocalsAreNotForeignWhenInternationalIsOff() {
        assertFalse(CountryIndex.isForeign("AL | Birmingham | CW 21 WTTO", "us"))
        assertTrue(CountryIndex.isForeign("UK | Sports", "us"))
    }

    @Test
    fun eventTitlesAreNotCountryCodes() {
        assertNull(CountryIndex.idFor("SEC+ / ACC extra 01: NO EVENT"))
        assertNull(CountryIndex.idFor("NCAAB 06: SE Louisiana vs. Dayton @ 23 Dec 07:00 PM ET"))
        assertNull(CountryIndex.idFor("NFHS Network 01: Away vs. Natomas High School"))
    }
}
