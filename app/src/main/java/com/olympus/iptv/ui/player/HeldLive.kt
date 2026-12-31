package com.olympus.iptv.ui.player

import androidx.media3.exoplayer.ExoPlayer
import com.olympus.iptv.data.Channel

internal object HeldLive {
    @Volatile var player: ExoPlayer? = null
        private set
    @Volatile var channel: Channel? = null
        private set
    @Volatile var playlistId: String? = null
        private set

    fun park(exo: ExoPlayer, playing: Channel, playlist: String?) {
        if (player !== exo) release()
        player = exo
        channel = playing
        playlistId = playlist
        exo.playWhenReady = true
    }

    fun take(channelId: String): ExoPlayer? {
        val held = player ?: return null
        if (channel?.id != channelId) return null
        player = null
        channel = null
        playlistId = null
        return held
    }

    fun matches(channelId: String?): Boolean =
        player != null && !channelId.isNullOrBlank() && channel?.id == channelId

    fun release() {
        val held = player
        player = null
        channel = null
        playlistId = null
        held?.let {
            it.playWhenReady = false
            it.stop()
            it.release()
        }
    }
}
