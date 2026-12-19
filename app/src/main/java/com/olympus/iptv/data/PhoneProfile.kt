package com.olympus.iptv.data

import android.app.ActivityManager
import android.content.Context
/**
 * Phone playback profiles from the device specs. A large-memory phone keeps the
 * full path. A budget phone takes the lighter path. Both start live TV on the
 * built-in player, which opened faster and held a steadier frame pace in the
 * phone scans. A later Player card change is kept.
 */
object PhoneProfile {
    const val FLAGSHIP = "phone-flagship"
    const val MID = "phone-mid"
    const val BUDGET = "phone-budget"

    @Volatile private var cached: String? = null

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
        val smallest = app.resources.configuration.smallestScreenWidthDp
        val profile = id(ramMb, lowRam, cores, smallest)
        cached = profile
        return profile
    }

    fun id(totalRamMb: Long, lowRamDevice: Boolean, cores: Int, smallestWidthDp: Int): String {
        if (lowRamDevice || totalRamMb in 1..3584 || (cores in 1..4 && totalRamMb in 1..4096)) {
            return BUDGET
        }
        if (totalRamMb >= 6144 && smallestWidthDp >= 400) return FLAGSHIP
        return MID
    }

    fun defaultEngine(profile: String): String = PlayerEngine.BUILTIN

    fun light(profile: String): Boolean = profile == BUDGET
}
