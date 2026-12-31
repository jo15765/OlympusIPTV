package com.olympus.iptv.playlist

import android.content.Context
import java.util.concurrent.ConcurrentHashMap

/**
 * Remembers how long each live channel took to show its first picture.
 * A silent start uses that time to decide when to walk or reconnect.
 */
object FirstByteStore {
    private const val PREFS = "olympus_first_byte"
    private const val MIN_WALK_MS = 8_000L
    private const val MAX_WALK_MS = 20_000L
    private val memory = ConcurrentHashMap<String, Int>()
    private val startedAt = ConcurrentHashMap<String, Long>()

    fun noteStart(channelId: String, now: Long = System.currentTimeMillis()) {
        if (channelId.isBlank()) return
        startedAt[channelId] = now
    }

    fun noteReady(context: Context, channelId: String, now: Long = System.currentTimeMillis()) {
        if (channelId.isBlank()) return
        val started = startedAt.remove(channelId) ?: return
        val elapsed = (now - started).toInt().coerceIn(200, 30_000)
        val previous = learnedMs(context, channelId)
        val next = if (previous == null) elapsed else ((previous * 3) + elapsed) / 4
        memory[channelId] = next
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt(channelId, next)
            .apply()
    }

    fun learnedMs(context: Context, channelId: String): Int? {
        if (channelId.isBlank()) return null
        memory[channelId]?.let { return it }
        val stored = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(channelId, 0)
        if (stored <= 0) return null
        memory[channelId] = stored
        return stored
    }

    fun walkAfterMs(context: Context, channelId: String): Long =
        walkDelayMs(learnedMs(context, channelId))

    fun walkDelayMs(learnedMs: Int?): Long {
        val learned = learnedMs?.toLong() ?: return 12_000L
        return (learned * 2L).coerceIn(MIN_WALK_MS, MAX_WALK_MS)
    }

    internal fun resetForTest() {
        memory.clear()
        startedAt.clear()
    }
}
