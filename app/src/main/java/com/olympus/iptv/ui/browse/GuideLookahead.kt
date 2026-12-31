package com.olympus.iptv.ui.browse

/**
 * How far the live guide reads past the rows on screen.
 * The first window paints what is visible. The background window keeps
 * filling further down so a later scroll already has listings.
 */
internal object GuideLookahead {
    const val ON_SCREEN_AHEAD_TV = 24
    const val ON_SCREEN_AHEAD_PHONE = 32
    const val PREFETCH_TV = 40
    const val PREFETCH_PHONE = 80
    const val BACKGROUND_AHEAD_TV = 80
    const val BACKGROUND_AHEAD_PHONE = 80
    const val CACHED_FILL = 80
    const val SCHEDULE_TV = 40
    const val SCHEDULE_TABLET = 24
    const val SCHEDULE_PHONE = 80

    fun aheadCount(touchPrimary: Boolean, phoneLive: Boolean): Int = when {
        phoneLive -> ON_SCREEN_AHEAD_PHONE
        touchPrimary -> ON_SCREEN_AHEAD_PHONE
        else -> ON_SCREEN_AHEAD_TV
    }

    fun backgroundCount(touchPrimary: Boolean): Int =
        if (touchPrimary) BACKGROUND_AHEAD_PHONE else BACKGROUND_AHEAD_TV

    fun prefetchCount(touchPrimary: Boolean): Int =
        if (touchPrimary) PREFETCH_PHONE else PREFETCH_TV

    fun scheduleCount(touchPrimary: Boolean, phoneLive: Boolean): Int = when {
        phoneLive -> SCHEDULE_PHONE
        touchPrimary -> SCHEDULE_TABLET
        else -> SCHEDULE_TV
    }

    fun endIndex(lastVisible: Int, size: Int, ahead: Int): Int {
        if (size <= 0) return -1
        if (lastVisible < 0) return (ahead - 1).coerceAtMost(size - 1)
        return (lastVisible + ahead).coerceAtMost(size - 1)
    }

    fun slice(size: Int, from: Int, count: Int): IntRange {
        if (size <= 0 || count <= 0 || from >= size) return IntRange.EMPTY
        val start = from.coerceAtLeast(0)
        val end = (start + count - 1).coerceAtMost(size - 1)
        return if (start > end) IntRange.EMPTY else start..end
    }
}
