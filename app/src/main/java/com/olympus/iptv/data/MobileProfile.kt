package com.olympus.iptv.data

import android.content.Context

/**
 * Phone and tablet playback profiles for the mobile APK. A tablet is a device
 * whose smallest width is at least 600 dp. A later Player card change is kept.
 */
object MobileProfile {
    fun current(context: Context): String {
        val smallest = TabletProfile.smallestWidthDp(context)
        return if (TabletProfile.isTablet(smallest)) {
            TabletProfile.current(context)
        } else {
            PhoneProfile.current(context)
        }
    }

    fun defaultEngine(profile: String): String = when {
        profile.startsWith("tablet-") -> TabletProfile.defaultEngine(profile)
        else -> PhoneProfile.defaultEngine(profile)
    }

    fun light(profile: String): Boolean =
        PhoneProfile.light(profile) || TabletProfile.light(profile)
}
