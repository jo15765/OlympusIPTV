package com.olympus.iptv.playlist

import com.olympus.iptv.data.Channel
import com.olympus.iptv.data.ContentKind
import org.junit.Assert.assertEquals
import org.junit.Test

class LiveStreamUrlTest {
    @Test
    fun liveXtreamPlaylistStartsOnRawStream() {
        val channel = Channel(
            id = "191719",
            name = "ESPN 2",
            streamUrl = "http://dispatcharr.example/live/user/secret/191719.m3u8",
            kind = ContentKind.LIVE
        )
        assertEquals(
            "http://dispatcharr.example/live/user/secret/191719.ts",
            LiveStreamUrl.playable(channel)
        )
    }

    @Test
    fun keepsQueryAndLeavesRealPlaylistsAlone() {
        assertEquals(
            "http://dispatcharr.example/live/user/secret/191719.ts?token=1",
            LiveStreamUrl.playable(
                ContentKind.LIVE,
                null,
                "http://dispatcharr.example/live/user/secret/191719.m3u8?token=1"
            )
        )
        val hls = "https://cdn.example/manifest/hls_variant/index.m3u8"
        assertEquals(hls, LiveStreamUrl.playable(ContentKind.LIVE, null, hls))
        val movie = "http://dispatcharr.example/movie/user/secret/9.m3u8"
        assertEquals(movie, LiveStreamUrl.playable(ContentKind.VOD, null, movie))
    }

    @Test
    fun rewritesStoredLiveCredentialsFromTheCurrentPlaylist() {
        val playlist = com.olympus.iptv.data.SavedPlaylist(
            id = "p1",
            name = "Home",
            type = com.olympus.iptv.data.PlaylistType.XTREAM,
            xtreamHost = "https://provider.example",
            xtreamUsername = "fresh-user",
            xtreamPassword = "fresh-pass"
        )
        val channel = Channel(
            id = "756",
            name = "ABC",
            streamUrl = "https://provider.example/live/old-user/old-pass/756.m3u8",
            kind = ContentKind.LIVE
        )
        assertEquals(
            "https://provider.example/live/fresh-user/fresh-pass/756.ts",
            LiveStreamUrl.playable(channel, playlist)
        )
    }
}
