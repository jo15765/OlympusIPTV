package com.olympus.iptv.ui.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import com.olympus.iptv.AppLog
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout

/**
 * Live playback through libVLC. Hardware video decode stays on, direct rendering
 * stays off, and one audio track plays on VLC's audio output.
 */
class VlcLiveSession(
    context: Context,
    private val layout: VLCVideoLayout,
    private val onPlaying: () -> Unit,
    private val onError: () -> Unit
) {
    private val app = context.applicationContext
    private var lib: LibVLC? = null
    private var player: MediaPlayer? = null
    private var attached = false
    private var focusRequest: AudioFocusRequest? = null
    @Volatile private var playing = false

    fun isPlaying(): Boolean = playing

    fun play(url: String, userAgent: String?, referer: String?) {
        val vlc = ensurePlayer()
        playing = false
        runCatching { vlc.stop() }
        requestAudio()
        val media = Media(vlcLib(), Uri.parse(url))
        media.setHWDecoderEnabled(true, false)
        media.addOption(":no-mediacodec-dr")
        media.addOption(":no-omxil-dr")
        media.addOption(":no-mediacodec-audio")
        media.addOption(":network-caching=2500")
        media.addOption(":live-caching=2500")
        media.addOption(":http-user-agent=${userAgent?.ifBlank { null } ?: "Olympus-IPTV"}")
        if (!referer.isNullOrBlank()) {
            media.addOption(":http-referrer=$referer")
        }
        com.olympus.iptv.vpn.AppTunnel.streamProxy()?.let { proxy ->
            media.addOption(":http-proxy=http://${proxy.hostString}:${proxy.port}")
        }
        vlc.media = media
        media.release()
        attach()
        vlc.play()
    }

    fun pause() {
        runCatching { player?.pause() }
    }

    fun resume() {
        runCatching { player?.play() }
    }

    fun stop() {
        playing = false
        runCatching { player?.stop() }
    }

    fun release() {
        playing = false
        runCatching { player?.stop() }
        detach()
        abandonAudio()
        runCatching { player?.release() }
        player = null
        runCatching { lib?.release() }
        lib = null
    }

    private fun vlcLib(): LibVLC {
        lib?.let { return it }
        val options = arrayListOf(
            "--aout=android_audiotrack",
            "--no-mediacodec-audio",
            "--network-caching=2500",
            "--live-caching=2500",
            "--no-mediacodec-dr",
            "--no-omxil-dr"
        )
        com.olympus.iptv.vpn.AppTunnel.streamProxy()?.let { proxy ->
            options.add("--http-proxy=http://${proxy.hostString}:${proxy.port}")
        }
        val created = LibVLC(app, options)
        lib = created
        return created
    }

    private fun ensurePlayer(): MediaPlayer {
        player?.let { return it }
        val created = MediaPlayer(vlcLib())
        created.setAudioOutput("android_audiotrack")
        created.setVolume(100)
        created.setEventListener { event ->
            when (event.type) {
                MediaPlayer.Event.Playing, MediaPlayer.Event.ESAdded -> {
                    playing = true
                    ensureAudioTrack(created)
                    if (event.type == MediaPlayer.Event.Playing) layout.post { onPlaying() }
                }
                MediaPlayer.Event.EncounteredError -> {
                    playing = false
                    AppLog.error("Player", "VLC could not play this channel", null)
                    layout.post { onError() }
                }
                MediaPlayer.Event.Stopped, MediaPlayer.Event.EndReached -> playing = false
            }
        }
        player = created
        return created
    }

    private fun ensureAudioTrack(created: MediaPlayer) {
        val selected = created.audioTrack
        val count = created.audioTracksCount
        if (count > 0 && selected < 0) {
            val first = created.audioTracks?.firstOrNull { it.id >= 0 }
            if (first != null) created.setAudioTrack(first.id)
        }
        AppLog.info(
            "Player",
            "VLC audio tracks=$count selected=${created.audioTrack} volume=${created.volume}"
        )
    }

    private fun requestAudio() {
        val manager = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (Build.VERSION.SDK_INT >= 26) {
            val request = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setOnAudioFocusChangeListener { }
                .build()
                .also { focusRequest = it }
            manager.requestAudioFocus(request)
        } else {
            @Suppress("DEPRECATION")
            manager.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        }
    }

    private fun abandonAudio() {
        val manager = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val request = focusRequest
        if (Build.VERSION.SDK_INT >= 26 && request != null) {
            manager.abandonAudioFocusRequest(request)
        } else {
            @Suppress("DEPRECATION")
            manager.abandonAudioFocus(null)
        }
    }

    private fun attach() {
        val vlc = player ?: return
        if (attached) return
        vlc.attachViews(layout, null, false, true)
        attached = true
    }

    private fun detach() {
        if (!attached) return
        runCatching { player?.detachViews() }
        attached = false
    }
}
