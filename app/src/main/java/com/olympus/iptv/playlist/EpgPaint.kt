package com.olympus.iptv.playlist

/**
 * First guide paint reads a short saved window. The rest of the stored
 * listings stay on disk and fill in after the row is on screen.
 */
object EpgPaint {
    const val BACK_MS = 2L * 60L * 60L * 1000L
    const val AHEAD_MS = 8L * 60L * 60L * 1000L

    fun fromMs(now: Long = System.currentTimeMillis()): Long = now - BACK_MS

    fun toMs(now: Long = System.currentTimeMillis()): Long = now + AHEAD_MS
}
