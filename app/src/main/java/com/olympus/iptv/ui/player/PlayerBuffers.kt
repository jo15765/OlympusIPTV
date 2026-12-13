package com.olympus.iptv.ui.player

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultLivePlaybackSpeedControl

object PlayerBuffers {
    const val MIN_MS = 8_000
    const val MAX_MS = 30_000
    const val PLAYBACK_MS = 1_000
    const val REBUFFER_MS = 2_000
    const val LIVE_TARGET_OFFSET_MS = 3_500L
    const val LIVE_MIN_OFFSET_MS = 1_200L
    const val LIVE_MAX_OFFSET_MS = 12_000L

    fun live(lowRam: Boolean = false, highEndTv: Boolean = false, timeshiftMinutes: Int = 0): DefaultLoadControl {
        val min = if (lowRam) 6_000 else MIN_MS
        val max = when {
            lowRam -> 16_000
            highEndTv -> 36_000
            else -> MAX_MS
        }
        val start = PLAYBACK_MS
        val extraBackMs = if (lowRam) 0 else (timeshiftMinutes.coerceIn(0, 60) * 15_000).coerceAtMost(120_000)
        val back = when {
            lowRam -> 4_000
            highEndTv -> 10_000 + extraBackMs
            else -> 8_000 + extraBackMs
        }
        val builder = DefaultLoadControl.Builder()
            .setBufferDurationsMs(min, max, start, REBUFFER_MS)
            .setBackBuffer(back, false)
        if (lowRam) {
            builder
                .setTargetBufferBytes(24 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false)
        } else {
            builder
                .setTargetBufferBytes(C.LENGTH_UNSET)
                .setPrioritizeTimeOverSizeThresholds(true)
        }
        return builder.build()
    }

    fun liveConfig(): MediaItem.LiveConfiguration =
        MediaItem.LiveConfiguration.Builder()
            .setTargetOffsetMs(LIVE_TARGET_OFFSET_MS)
            .setMinOffsetMs(LIVE_MIN_OFFSET_MS)
            .setMaxOffsetMs(LIVE_MAX_OFFSET_MS)
            .setMinPlaybackSpeed(0.97f)
            .setMaxPlaybackSpeed(1.04f)
            .build()

    fun liveSpeedControl(): DefaultLivePlaybackSpeedControl =
        DefaultLivePlaybackSpeedControl.Builder()
            .setFallbackMinPlaybackSpeed(0.97f)
            .setFallbackMaxPlaybackSpeed(1.04f)
            .setMinUpdateIntervalMs(1_000)
            .setMaxLiveOffsetErrorMsForUnitSpeed(750)
            .build()
}
