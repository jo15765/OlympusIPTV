package com.olympus.iptv.playlist

import com.olympus.iptv.data.EpgProgram

internal object EpgDiff {
    fun same(left: List<EpgProgram>, right: List<EpgProgram>): Boolean {
        if (left.size != right.size) return false
        for (index in left.indices) {
            val a = left[index]
            val b = right[index]
            if (a.startMillis != b.startMillis || a.endMillis != b.endMillis || a.title != b.title) {
                return false
            }
        }
        return true
    }

    fun coversNow(programs: List<EpgProgram>, now: Long, aheadMs: Long = 30L * 60L * 1000L): Boolean {
        if (programs.isEmpty()) return false
        val horizon = now + aheadMs
        return programs.any { it.startMillis <= now && it.endMillis > now } &&
            programs.any { it.endMillis >= horizon }
    }
}
