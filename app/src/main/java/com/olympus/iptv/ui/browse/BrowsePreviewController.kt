package com.olympus.iptv.ui.browse

import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import coil3.load
import coil3.request.error
import coil3.request.placeholder
import com.olympus.iptv.OlympusIptvApp
import com.olympus.iptv.R
import com.olympus.iptv.data.Channel
import com.olympus.iptv.data.ContentKind
import com.olympus.iptv.databinding.ActivityBrowseBinding
import com.olympus.iptv.ui.channelLogo
import com.olympus.iptv.ui.player.StreamSessions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class BrowsePreviewController(
    private val activity: AppCompatActivity,
    private val binding: ActivityBrowseBinding,
    private val touchPrimary: Boolean,
    private val epgNowTitle: (String) -> String?,
    private val focusAllowsPreview: () -> Boolean,
    private val focusedChannelId: () -> String?,
    private val allowPlayback: () -> Boolean = { !touchPrimary }
) {
    private var previewPlayer: ExoPlayer? = null
    private var previewPace: com.olympus.iptv.ui.player.RawStreamPace? = null
    private var previewControl: com.olympus.iptv.ui.player.ChannelLoadControl? = null
    private var previewChannelId: String? = null
    private var previewChannel: Channel? = null
    private var previewJob: Job? = null

    private var armedId: String? = null

    /** First click starts the preview. The next click on that same channel plays it full screen. */
    fun previewOnClick(channel: Channel): Boolean {
        if (channel.kind != ContentKind.LIVE) return false
        if (binding.channelList.scrollState != androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE ||
            binding.programList.scrollState != androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE
        ) {
            return true
        }
        if (armedId == channel.id) {
            armedId = null
            return false
        }
        armedId = channel.id
        queue(channel, liveSection = true)
        return true
    }

    fun queue(channel: Channel, liveSection: Boolean) {
        if (!liveSection || channel.kind != ContentKind.LIVE) return
        if (binding.channelList.scrollState != androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE ||
            binding.programList.scrollState != androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE
        ) {
            return
        }
        updateCaption(channel)
        if (channel.id != previewChannelId) {
            pause()
            showStill(channel)
        }
        if (!allowPlayback() || !focusAllowsPreview() || com.olympus.iptv.ui.DeviceForm.isLowRam(activity) ||
            com.olympus.iptv.ui.DeviceForm.lightDevice(activity)
        ) {
            previewJob?.cancel()
            pause()
            return
        }
        if (channel.streamUrl.isNotBlank()) {
            playWhenReady(channel)
            return
        }
        previewJob?.cancel()
        val wanted = channel.id
        previewJob = activity.lifecycleScope.launch {
            val playable = withContext(Dispatchers.IO) { channelWithUrl(channel) }
            if (activity.isDestroyed || playable.streamUrl.isBlank()) return@launch
            if (focusedChannelId() != null && focusedChannelId() != wanted) return@launch
            updateCaption(playable)
            playWhenReady(playable)
        }
    }

    private fun fullScreenOwnsPlayback(): Boolean =
        (activity.application as OlympusIptvApp).fullScreenOwnsPlayback

    private fun playWhenReady(channel: Channel) {
        if (fullScreenOwnsPlayback()) return
        val immediate = binding.previewCard.visibility == android.view.View.VISIBLE
        if (channel.id == previewChannelId && previewPlayer != null) {
            if (previewPlayer?.playWhenReady == false) {
                if (immediate) {
                    attachSurface()
                    previewPlayer?.playWhenReady = true
                    (activity.application as OlympusIptvApp).setPreviewPlayback(true)
                } else {
                    previewJob = activity.lifecycleScope.launch {
                        delay(SETTLE_MS)
                        if (activity.isDestroyed || !focusAllowsPreview()) return@launch
                        if (focusedChannelId() != channel.id) return@launch
                        attachSurface()
                        previewPlayer?.playWhenReady = true
                        (activity.application as OlympusIptvApp).setPreviewPlayback(true)
                    }
                }
            }
            return
        }
        if (immediate) {
            start(channel)
            return
        }
        previewJob = activity.lifecycleScope.launch {
            delay(SETTLE_MS)
            if (activity.isDestroyed || !focusAllowsPreview()) return@launch
            if (focusedChannelId() != null && focusedChannelId() != channel.id) return@launch
            start(channel)
        }
    }

    private fun channelWithUrl(channel: Channel): Channel {
        if (channel.streamUrl.isNotBlank()) return channel
        val browse = activity as? BrowseActivity ?: return channel
        val playlistId = browse.playlist?.id ?: return channel
        val stored = (browse.application as OlympusIptvApp).catalogDb.readChannel(
            playlistId,
            com.olympus.iptv.playlist.CatalogDb.LIVE,
            channel.id
        )
        return stored?.takeIf { it.streamUrl.isNotBlank() } ?: channel
    }

    fun start(channel: Channel) {
        if (fullScreenOwnsPlayback()) return
        if (!allowPlayback() || channel.streamUrl.isBlank()) return
        if (com.olympus.iptv.ui.DeviceForm.isLowRam(activity) || com.olympus.iptv.ui.DeviceForm.lightDevice(activity)) {
            showStill(channel)
            return
        }
        previewChannel = channel
        val player = previewPlayer ?: ExoPlayer.Builder(activity)
            .setTrackSelector(DefaultTrackSelector(activity))
            .setLoadControl(
                com.olympus.iptv.ui.player.PlayerBuffers.channelControl(
                    com.olympus.iptv.ui.player.PlayerBuffers.preview(
                        lowRam = com.olympus.iptv.ui.DeviceForm.isLowRam(activity)
                    )
                ).also { previewControl = it }
            )
            .setLivePlaybackSpeedControl(
                com.olympus.iptv.ui.player.PlayerBuffers.steadySpeed(
                    com.olympus.iptv.ui.player.PlayerBuffers.liveSpeedControl()
                ) { previewControl?.rawLive == true }
            )
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(activity, com.olympus.iptv.ui.player.PlayerBuffers.extractors())
                    .setDataSourceFactory(
                    com.olympus.iptv.playlist.StreamHeaders.httpFactory(
                        activity,
                        { (activity as? BrowseActivity)?.playlist?.id },
                        { previewChannel }
                    )
                )
            )
            .build()
            .also { created ->
                created.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                        .build(),
                    true
                )
                created.volume = 1f
                created.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_READY) {
                            binding.previewStill.visibility = android.view.View.GONE
                            (activity.application as OlympusIptvApp).pictureUp()
                            previewChannelId?.let { id ->
                                com.olympus.iptv.playlist.FirstByteStore.noteReady(activity, id)
                            }
                        }
                    }

                    override fun onRenderedFirstFrame() {
                        (activity.application as OlympusIptvApp).pictureUp()
                        previewChannelId?.let { id ->
                            com.olympus.iptv.playlist.FirstByteStore.noteReady(activity, id)
                        }
                    }
                })
                previewPlayer = created
                if (previewPace == null) {
                    previewPace = com.olympus.iptv.ui.player.RawStreamPace { previewPlayer }.also { it.start() }
                }
            }
        previewChannelId?.let { previous ->
            if (previous != channel.id) StreamSessions.remove("preview:$previous")
        }
        previewChannelId = channel.id
        player.volume = 1f
        attachSurface()
        val previewPlaylist = (activity as? BrowseActivity)?.playlist
        com.olympus.iptv.playlist.DispatcharrLive.ensure(previewPlaylist)
        val playable = com.olympus.iptv.playlist.LiveStreamUrl.playable(
            channel,
            previewPlaylist
        )
        com.olympus.iptv.playlist.LiveHop.prefetch(playable)
        val playUrl = com.olympus.iptv.playlist.LiveHop.ready(playable)
        val media = if (channel.kind == ContentKind.LIVE &&
            !com.olympus.iptv.ui.player.PlayerBuffers.isRawLiveUrl(playUrl)
        ) {
            MediaItem.Builder()
                .setUri(playUrl)
                .setLiveConfiguration(com.olympus.iptv.ui.player.PlayerBuffers.liveConfig())
                .build()
        } else if (channel.kind == ContentKind.LIVE) {
            MediaItem.Builder()
                .setUri(playUrl)
                .setMimeType(androidx.media3.common.MimeTypes.VIDEO_MP2T)
                .build()
        } else {
            MediaItem.fromUri(playUrl)
        }
        player.setMediaItem(media)
        player.prepare()
        player.playWhenReady = true
        (activity.application as OlympusIptvApp).beginTune()
        com.olympus.iptv.playlist.FirstByteStore.noteStart(channel.id)
        (activity.application as OlympusIptvApp).setPreviewPlayback(true)
        StreamSessions.set("preview:${channel.id}", channel.name, "Guide preview")
        updateCaption(channel)
    }

    fun handOff(channel: Channel) {
        val warm = previewPlayer
        if (warm != null && previewChannelId == channel.id) {
            val app = activity.application as OlympusIptvApp
            app.warmPlayer = warm
            app.warmChannelId = channel.id
            previewPlayer = null
            previewChannelId = null
            previewChannel = null
            StreamSessions.remove("preview:${channel.id}")
            previewJob?.cancel()
            detachSurface(warm)
            (activity.application as OlympusIptvApp).setPreviewPlayback(false)
        } else {
            stop()
        }
    }

    fun stop() {
        previewJob?.cancel()
        previewChannelId?.let { StreamSessions.remove("preview:$it") }
        previewChannelId = null
        previewChannel = null
        detachSurface(previewPlayer)
        previewPlayer?.stop()
        previewPlayer?.clearMediaItems()
        previewPlayer?.release()
        previewPlayer = null
        (activity.application as OlympusIptvApp).setPreviewPlayback(false)
        (activity.application as OlympusIptvApp).releasePlaybackHold()
    }

    fun pause() {
        previewPlayer?.playWhenReady = false
        detachSurface(previewPlayer)
        if (previewChannelId != null) binding.previewStill.visibility = android.view.View.VISIBLE
        (activity.application as OlympusIptvApp).setPreviewPlayback(false)
        (activity.application as OlympusIptvApp).releasePlaybackHold()
    }

    fun release() {
        previewJob?.cancel()
        previewChannelId?.let { StreamSessions.remove("preview:$it") }
        detachSurface(previewPlayer)
        previewPace?.stop()
        previewPace = null
        previewPlayer?.release()
        previewPlayer = null
        previewChannelId = null
        previewChannel = null
        (activity.application as OlympusIptvApp).setPreviewPlayback(false)
        (activity.application as OlympusIptvApp).releasePlaybackHold()
    }

    private fun attachSurface() {
        val player = previewPlayer ?: return
        if (binding.previewPlayer.player !== player) binding.previewPlayer.player = player
    }

    private fun detachSurface(player: ExoPlayer?) {
        if (binding.previewPlayer.player === player || binding.previewPlayer.player != null) {
            binding.previewPlayer.player = null
        }
        player?.clearVideoSurface()
    }

    fun showGuidePip(channel: Channel, onExpand: (Channel) -> Unit) {
        if (channel.kind != ContentKind.LIVE || !channel.seriesId.isNullOrBlank() || channel.streamUrl.isBlank()) return
        binding.previewCard.visibility = android.view.View.VISIBLE
        binding.previewCard.setOnClickListener { onExpand(channel) }
        binding.previewCard.isClickable = true
        binding.previewCard.isFocusable = false
        queue(channel, liveSection = true)
    }

    fun hideCard() {
        binding.previewCard.visibility = android.view.View.GONE
    }

    private fun updateCaption(channel: Channel) {
        val show = com.olympus.iptv.playlist.ShowGuide.bingeShowName(channel.name)
        val episode = com.olympus.iptv.playlist.ShowGuide.airingEpisode(channel.name)
        val program = epgNowTitle(channel.id)?.takeIf { it.isNotBlank() }
        if (show != null && episode != null) {
            binding.previewTitle.text = show
            binding.previewCaption.text = episode
            return
        }
        binding.previewTitle.text = channel.name
        val caption = when {
            program != null && com.olympus.iptv.playlist.ShowGuide.isEpisode(program) -> program
            episode != null -> episode
            else -> program
        }
        binding.previewCaption.text = caption ?: "Select a channel to watch"
    }

    private fun showStill(channel: Channel) {
        binding.previewStill.visibility = android.view.View.VISIBLE
        val logo = channel.logoUrl?.takeIf { it.isNotBlank() }
        if (logo == null) {
            binding.previewStill.setImageResource(R.drawable.ic_channel_placeholder)
            return
        }
        val px = (96 * binding.previewStill.resources.displayMetrics.density).toInt().coerceAtLeast(1)
        binding.previewStill.load(logo) {
            channelLogo(px)
            placeholder(R.drawable.ic_channel_placeholder)
            error(R.drawable.ic_channel_placeholder)
        }
    }

    private companion object {
        const val SETTLE_MS = 1_200L
    }
}
