package com.olympus.iptv.data

import android.app.ActivityManager
import android.content.Context

/**
 * Tablet playback profiles from the device specs. A high-end tablet keeps the
 * full path. A budget tablet takes the lighter path. Tablets start live TV on
 * the built-in player, matching the phone scans. A later Player card change is kept.
 */
object TabletProfile {
    const val FLAGSHIP = "tablet-flagship"
    const val MID = "tablet-mid"
    const val BUDGET = "tablet-budget"
    const val TABLET_SMALLEST_DP = 600

    @Volatile private var cached: String? = null

    fun isTablet(smallestWidthDp: Int): Boolean = smallestWidthDp >= TABLET_SMALLEST_DP

    fun smallestWidthDp(context: Context): Int {
        val cfg = maxOf(
            context.resources.configuration.smallestScreenWidthDp,
            context.applicationContext.resources.configuration.smallestScreenWidthDp
        )
        val metrics = context.resources.displayMetrics
        val fromPixels = if (metrics.density > 0f && metrics.widthPixels > 0 && metrics.heightPixels > 0) {
            (minOf(metrics.widthPixels, metrics.heightPixels) / metrics.density).toInt()
        } else {
            0
        }
        return maxOf(cfg, fromPixels)
    }

    fun current(context: Context): String {
        cached?.let { return it }
        val app = context.applicationContext
        val manager = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mem = ActivityManager.MemoryInfo()
        manager?.getMemoryInfo(mem)
        @Suppress("DEPRECATION")
        val lowRam = manager?.isLowRamDevice == true
        val ramMb = mem.totalMem / (1024L * 1024L)
        val cores = Runtime.getRuntime().availableProcessors()
        val smallest = smallestWidthDp(context)
        val profile = id(ramMb, lowRam, cores, smallest)
        cached = profile
        return profile
    }

    fun id(totalRamMb: Long, lowRamDevice: Boolean, cores: Int, smallestWidthDp: Int): String {
        if (lowRamDevice || totalRamMb in 1..3072 || (cores in 1..4 && totalRamMb in 1..4096)) {
            return BUDGET
        }
        if (totalRamMb >= 6144 && smallestWidthDp >= 720) return FLAGSHIP
        return MID
    }

    fun defaultEngine(profile: String): String = PlayerEngine.BUILTIN

    fun light(profile: String): Boolean = profile == BUDGET
}
