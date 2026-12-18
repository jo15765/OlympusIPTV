package com.olympus.iptv.ui.player

import android.content.Context
import android.net.Uri
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.olympus.iptv.AppLog
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer

/**
 * Live playback through libVLC. Hardware decode stays on, and direct rendering
 * stays off so VLC's own clock presents the frames.
 */
class VlcLiveSession(
    context: Context,
    private val surface: SurfaceView,
    private val onPlaying: () -> Unit,
    private val onError: () -> Unit
) {
    private val app = context.applicationContext
    private var lib: LibVLC? = null
    private var player: MediaPlayer? = null
    private var attached = false
    @Volatile private var playing = false

    private val holderCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            attach()
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            player?.vlcVout?.setWindowSize(width, height)
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            detach()
        }
    }

    init {
        surface.holder.addCallback(holderCallback)
    }

    fun isPlaying(): Boolean = playing

    fun play(url: String, userAgent: String?, referer: String?) {
        val vlc = ensurePlayer()
        playing = false
        val media = Media(vlcLib(), Uri.parse(url))
        media.setHWDecoderEnabled(true, false)
        media.addOption(":codec=mediacodec,all")
        media.addOption(":no-mediacodec-dr")
        media.addOption(":no-omxil-dr")
        media.addOption(":network-caching=1500")
        media.addOption(":live-caching=1500")
        media.addOption(":http-user-agent=${userAgent?.ifBlank { null } ?: "Olympus-IPTV"}")
        if (!referer.isNullOrBlank()) {
            media.addOption(":http-referrer=$referer")
        }
        vlc.media = media
        media.release()
        if (surface.holder.surface?.isValid == true) attach()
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
        surface.holder.removeCallback(holderCallback)
        detach()
        runCatching { player?.release() }
        player = null
        runCatching { lib?.release() }
        lib = null
    }

    private fun vlcLib(): LibVLC {
        lib?.let { return it }
        val created = LibVLC(
            app,
            arrayListOf(
                "--network-caching=1500",
                "--live-caching=1500",
                "--no-mediacodec-dr",
                "--no-omxil-dr",
                "--drop-late-frames",
                "--skip-frames"
            )
        )
        lib = created
        return created
    }

    private fun ensurePlayer(): MediaPlayer {
        player?.let { return it }
        val created = MediaPlayer(vlcLib())
        created.setEventListener { event ->
            when (event.type) {
                MediaPlayer.Event.Playing -> {
                    playing = true
                    surface.post { onPlaying() }
                }
                MediaPlayer.Event.EncounteredError -> {
                    playing = false
                    AppLog.error("Player", "VLC could not play this channel", null)
                    surface.post { onError() }
                }
                MediaPlayer.Event.Stopped, MediaPlayer.Event.EndReached -> playing = false
            }
        }
        player = created
        return created
    }

    private fun attach() {
        val vlc = player ?: return
        if (attached) return
        val vout = vlc.vlcVout
        vout.setVideoView(surface)
        vout.attachViews()
        attached = true
        val width = surface.width
        val height = surface.height
        if (width > 0 && height > 0) vout.setWindowSize(width, height)
    }

    private fun detach() {
        if (!attached) return
        runCatching { player?.vlcVout?.detachViews() }
        attached = false
    }
}
