package com.olympus.iptv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneProfileTest {
    @Test
    fun noteClassPhoneIsFlagship() {
        val profile = PhoneProfile.id(8192, false, 8, 411)
        assertEquals(PhoneProfile.FLAGSHIP, profile)
        assertEquals(PlayerEngine.BUILTIN, PhoneProfile.defaultEngine(profile))
        assertFalse(PhoneProfile.light(profile))
    }

    @Test
    fun budgetPhoneTakesTheLightPath() {
        val profile = PhoneProfile.id(2560, false, 4, 360)
        assertEquals(PhoneProfile.BUDGET, profile)
        assertEquals(PlayerEngine.BUILTIN, PhoneProfile.defaultEngine(profile))
        assertTrue(PhoneProfile.light(profile))
    }

    @Test
    fun midPhoneStaysOnTheFullPath() {
        val profile = PhoneProfile.id(5120, false, 8, 400)
        assertEquals(PhoneProfile.MID, profile)
        assertFalse(PhoneProfile.light(profile))
    }

    @Test
    fun fourCorePhoneWithFourGigKeepsTheFullPath() {
        val profile = PhoneProfile.id(4096, false, 4, 400)
        assertEquals(PhoneProfile.MID, profile)
        assertFalse(PhoneProfile.light(profile))
    }
}
