package com.olympus.iptv.ui.player

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultLivePlaybackSpeedControl
import androidx.media3.exoplayer.LivePlaybackSpeedControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.TsExtractor

object PlayerBuffers {
    const val MIN_MS = 8_000
    const val MAX_MS = 30_000
    const val PLAYBACK_MS = 1_200
    const val REBUFFER_MS = 2_000
    const val LIVE_TARGET_OFFSET_MS = 1_000L
    const val LIVE_MIN_OFFSET_MS = 700L
    const val LIVE_MAX_OFFSET_MS = 8_000L
    /** Media time held before a raw live file starts. */
    const val RAW_CUSHION_MS = 1_200L
    /** Shorter hold for a smaller app heap, so the first picture is not waiting on the full cushion. */
    const val RAW_CUSHION_LIGHT_MS = 800L
    /** Media time required again after a stall, so playback does not resume into the next gap. */
    const val RAW_REFILL_MS = 1_500L
    const val RAW_REFILL_LIGHT_MS = 900L
    /** Phone live playback holds enough media to cover a short network gap. */
    const val RAW_CUSHION_TUNNEL_MS = 8_000L
    const val RAW_REFILL_TUNNEL_MS = 10_000L
    /** After the first picture, phone live playback keeps filling to this reserve. */
    const val RAW_RESERVE_TUNNEL_MS = 20_000L
    /** Mobile Dispatcharr clients join this many seconds behind live so the reserve can fill. */
    const val MOBILE_BEHIND_SECONDS = 12

    fun live(
        lowRam: Boolean = false,
        highEndTv: Boolean = false,
        timeshiftMinutes: Int = 0,
        phoneLive: Boolean = false
    ): DefaultLoadControl {
        val min = when {
            phoneLive -> RAW_RESERVE_TUNNEL_MS.toInt()
            lowRam -> 5_000
            else -> MIN_MS
        }
        val max = when {
            phoneLive -> 120_000
            lowRam -> 12_000
            highEndTv -> 36_000
            else -> MAX_MS
        }
        val start = if (lowRam) 300 else PLAYBACK_MS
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
        if (lowRam && !phoneLive) {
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

    fun isRawLiveUrl(url: String?): Boolean {
        val path = url.orEmpty().substringBefore('?').substringBefore('#')
        if (path.endsWith(".ts", ignoreCase = true)) return true
        return com.olympus.iptv.playlist.DispatcharrClient.isProxyUrl(path)
    }

    fun extractors(): DefaultExtractorsFactory =
        DefaultExtractorsFactory()
            .setTsExtractorMode(TsExtractor.MODE_SINGLE_PMT)
            .setTsExtractorTimestampSearchBytes(TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES * 4)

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

    fun channelControl(base: DefaultLoadControl): ChannelLoadControl = ChannelLoadControl(base)

    fun steadySpeed(fallback: LivePlaybackSpeedControl, rawLive: () -> Boolean): LivePlaybackSpeedControl =
        SteadyRawSpeed(fallback, rawLive)
}

/**
 * A raw live file arrives about as fast as it plays. Holding a short stretch
 * of it before the clock starts covers the first late packet without making
 * the channel sit for several seconds. Real playlists keep the one-second offset.
 */
class ChannelLoadControl(
    private val base: DefaultLoadControl
) : LoadControl {
    @Volatile var rawLive: Boolean = false
    @Volatile var lightStart: Boolean = false
    @Volatile var tunnelLive: Boolean = false

    // Media3 calls the PlayerId overloads. Those Java defaults are not forwarded by
    // Kotlin `by` delegation, and the no-arg defaults throw "not implemented".
    override fun onPrepared(playerId: PlayerId) = base.onPrepared(playerId)

    override fun onTracksSelected(
        parameters: LoadControl.Parameters,
        trackGroups: TrackGroupArray,
        trackSelections: Array<out ExoTrackSelection?>
    ) = base.onTracksSelected(parameters, trackGroups, trackSelections)

    override fun onStopped(playerId: PlayerId) = base.onStopped(playerId)

    override fun onReleased(playerId: PlayerId) = base.onReleased(playerId)

    override fun getAllocator(playerId: PlayerId): Allocator = base.getAllocator(playerId)

    override fun getBackBufferDurationUs(playerId: PlayerId): Long = base.getBackBufferDurationUs(playerId)

    override fun retainBackBufferFromKeyframe(playerId: PlayerId): Boolean =
        base.retainBackBufferFromKeyframe(playerId)

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
        rawLive = rawTs(parameters)
        if (tunnelLive && rawLive) {
            return true
        }
        return base.shouldContinueLoading(parameters)
    }

    override fun shouldContinuePreloading(
        playerId: PlayerId,
        timeline: Timeline,
        mediaPeriodId: MediaSource.MediaPeriodId,
        bufferedDurationUs: Long
    ): Boolean = base.shouldContinuePreloading(playerId, timeline, mediaPeriodId, bufferedDurationUs)

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean {
        rawLive = rawTs(parameters)
        if (!rawLive) return base.shouldStartPlayback(parameters)
        val holdMs = when {
            tunnelLive && parameters.rebuffering -> PlayerBuffers.RAW_REFILL_TUNNEL_MS
            tunnelLive -> PlayerBuffers.RAW_CUSHION_TUNNEL_MS
            parameters.rebuffering && lightStart -> PlayerBuffers.RAW_REFILL_LIGHT_MS
            parameters.rebuffering -> PlayerBuffers.RAW_REFILL_MS
            lightStart -> PlayerBuffers.RAW_CUSHION_LIGHT_MS
            else -> PlayerBuffers.RAW_CUSHION_MS
        }
        return parameters.bufferedDurationUs >= holdMs * 1_000L
    }

    private fun rawTs(parameters: LoadControl.Parameters): Boolean {
        val timeline = parameters.timeline
        if (timeline.isEmpty) return false
        val period = androidx.media3.common.Timeline.Period()
        val index = timeline.getIndexOfPeriod(parameters.mediaPeriodId.periodUid)
        if (index == C.INDEX_UNSET) return false
        timeline.getPeriod(index, period)
        val window = timeline.getWindow(period.windowIndex, androidx.media3.common.Timeline.Window())
        val live = window.isLive || window.durationUs == C.TIME_UNSET
        if (!live) return false
        val uri = window.mediaItem.localConfiguration?.uri?.toString().orEmpty()
        return PlayerBuffers.isRawLiveUrl(uri)
    }
}

private class SteadyRawSpeed(
    private val fallback: LivePlaybackSpeedControl,
    private val rawLive: () -> Boolean
) : LivePlaybackSpeedControl {
    override fun setLiveConfiguration(liveConfiguration: MediaItem.LiveConfiguration) {
        fallback.setLiveConfiguration(liveConfiguration)
    }

    override fun setTargetLiveOffsetOverrideUs(liveOffsetUs: Long) {
        fallback.setTargetLiveOffsetOverrideUs(liveOffsetUs)
    }

    override fun notifyRebuffer() {
        fallback.notifyRebuffer()
    }

    override fun getTargetLiveOffsetUs(): Long = fallback.targetLiveOffsetUs

    override fun getAdjustedPlaybackSpeed(liveOffsetUs: Long, bufferedDurationUs: Long): Float {
        if (rawLive()) return 1f
        return fallback.getAdjustedPlaybackSpeed(liveOffsetUs, bufferedDurationUs)
    }
}

/**
 * Kept so the player and the guide preview share one place to stop a speed nudge.
 * Changing speed on this box makes the picture jump, so live playback stays at 1.0.
 */
class RawStreamPace(private val player: () -> Player?) {
    fun start() {
        val exo = player() ?: return
        val speed = exo.playbackParameters.speed
        if (speed < 0.99f) runCatching { exo.setPlaybackSpeed(1f) }.let { }
    }

    fun stop() = Unit
}
