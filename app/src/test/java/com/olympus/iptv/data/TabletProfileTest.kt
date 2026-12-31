package com.olympus.iptv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TabletProfileTest {
    @Test
    fun highEndTabletIsFlagship() {
        val profile = TabletProfile.id(8192, false, 8, 800)
        assertEquals(TabletProfile.FLAGSHIP, profile)
        assertEquals(PlayerEngine.BUILTIN, TabletProfile.defaultEngine(profile))
        assertFalse(TabletProfile.light(profile))
        assertTrue(TabletProfile.isTablet(800))
    }

    @Test
    fun budgetTabletTakesTheLightPath() {
        val profile = TabletProfile.id(2560, false, 4, 600)
        assertEquals(TabletProfile.BUDGET, profile)
        assertEquals(PlayerEngine.BUILTIN, TabletProfile.defaultEngine(profile))
        assertTrue(TabletProfile.light(profile))
    }

    @Test
    fun midTabletStaysOnTheFullPath() {
        val profile = TabletProfile.id(4096, false, 6, 800)
        assertEquals(TabletProfile.MID, profile)
        assertFalse(TabletProfile.light(profile))
    }

    @Test
    fun fourCoreTabletWithFourGigKeepsTheFullPath() {
        val profile = TabletProfile.id(4096, false, 4, 800)
        assertEquals(TabletProfile.MID, profile)
        assertFalse(TabletProfile.light(profile))
    }

    @Test
    fun phoneWidthIsNotATablet() {
        assertFalse(TabletProfile.isTablet(411))
        assertTrue(MobileProfile.light(TabletProfile.BUDGET))
        assertFalse(MobileProfile.light(TabletProfile.FLAGSHIP))
        assertEquals(PlayerEngine.BUILTIN, MobileProfile.defaultEngine(TabletProfile.MID))
    }
}
