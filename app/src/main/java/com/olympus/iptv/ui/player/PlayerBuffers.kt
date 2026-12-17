package com.olympus.iptv.ui.player

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultLivePlaybackSpeedControl
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor

object PlayerBuffers {
    const val MIN_MS = 8_000
    const val MAX_MS = 30_000
    const val PLAYBACK_MS = 1_000
    const val REBUFFER_MS = 2_000
    const val LIVE_TARGET_OFFSET_MS = 1_000L
    const val LIVE_MIN_OFFSET_MS = 700L
    const val LIVE_MAX_OFFSET_MS = 8_000L

    fun live(lowRam: Boolean = false, highEndTv: Boolean = false, timeshiftMinutes: Int = 0): DefaultLoadControl {
        val min = if (lowRam) 5_000 else MIN_MS
        val max = when {
            lowRam -> 12_000
            highEndTv -> 36_000
            else -> MAX_MS
        }
        val start = if (lowRam) 650 else PLAYBACK_MS
        val rebuffer = if (lowRam) 1_500 else REBUFFER_MS
        val extraBackMs = if (lowRam) 0 else (timeshiftMinutes.coerceIn(0, 60) * 15_000).coerceAtMost(120_000)
        val back = when {
            lowRam -> 2_500
            highEndTv -> 10_000 + extraBackMs
            else -> 8_000 + extraBackMs
        }
        val builder = DefaultLoadControl.Builder()
            .setBufferDurationsMs(min, max, start, rebuffer)
            .setBackBuffer(back, false)
        if (lowRam) {
            builder
                .setTargetBufferBytes(14 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false)
        } else {
            builder
                .setTargetBufferBytes(C.LENGTH_UNSET)
                .setPrioritizeTimeOverSizeThresholds(true)
        }
        return builder.build()
    }

    fun preview(lowRam: Boolean = false): DefaultLoadControl {
        val builder = DefaultLoadControl.Builder()
            .setBufferDurationsMs(if (lowRam) 3_000 else 4_000, if (lowRam) 10_000 else 20_000, 500, 1_500)
            .setBackBuffer(if (lowRam) 2_000 else 5_000, false)
            .setTargetBufferBytes((if (lowRam) 10 else 20) * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
        return builder.build()
    }

    fun extractors(): DefaultExtractorsFactory =
        DefaultExtractorsFactory()
            .setTsExtractorMode(TsExtractor.MODE_SINGLE_PMT)
            .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES)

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
