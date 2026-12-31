package com.olympus.iptv.playlist

import com.olympus.iptv.data.Channel
import com.olympus.iptv.data.ContentKind
import com.olympus.iptv.data.PlaylistType
import com.olympus.iptv.data.SavedPlaylist
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DispatcharrLiveTest {
    private val playlist = SavedPlaylist(
        id = "p1",
        name = "Home",
        type = PlaylistType.XTREAM,
        xtreamHost = "http://dispatcharr.example",
        xtreamUsername = "user",
        xtreamPassword = "secret"
    )

    @Before
    fun reset() {
        DispatcharrLive.clear()
        DispatcharrLive.cloudWalk = null
        DispatcharrLive.mapLoader = null
        DispatcharrClient.resetHttp()
        LiveHop.clear()
    }

    @After
    fun restore() {
        DispatcharrLive.clear()
        DispatcharrLive.cloudWalk = null
        DispatcharrLive.mapLoader = null
        DispatcharrClient.resetHttp()
        LiveHop.clear()
        LiveHop.resetClient()
    }

    @Test
    fun detectsDispatcharrFromTheTokenEndpoint() {
        DispatcharrClient.http = DispatcharrClient.HttpCall { method, url, _, _ ->
            when {
                url.endsWith("/api/accounts/token/") && method == "GET" ->
                    DispatcharrClient.Reply(405, """{"detail":"Method \"GET\" not allowed."}""", "application/json")
                else -> DispatcharrClient.Reply(404, "", "text/plain")
            }
        }
        assertTrue(DispatcharrClient.looksLikeDispatcharr("http://dispatcharr.example"))
    }

    @Test
    fun rewritesLiveXtreamUrlToDispatcharrProxyWhenMapped() {
        DispatcharrLive.seed(
            playlist,
            detected = true,
            access = null,
            map = mapOf("191719" to "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")
        )
        val channel = Channel(
            id = "191719",
            name = "ESPN 2",
            streamUrl = "http://dispatcharr.example/live/user/secret/191719.m3u8",
            kind = ContentKind.LIVE
        )
        assertEquals(
            DispatcharrClient.proxyUrl(
                "http://dispatcharr.example",
                "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
            ),
            LiveStreamUrl.playable(channel, playlist)
        )
        assertTrue(DispatcharrLive.stayOnHost(LiveStreamUrl.playable(channel, playlist)))
        assertFalse(LiveHop.shouldProbe(LiveStreamUrl.playable(channel, playlist)))
    }

    @Test
    fun keepsXtreamLiveUrlWhenCloudCatalogHasNoUuid() {
        DispatcharrLive.seed(playlist, detected = true, access = null, map = emptyMap())
        val channel = Channel(
            id = "191719",
            name = "ESPN 2",
            streamUrl = "http://dispatcharr.example/live/user/secret/191719.m3u8",
            kind = ContentKind.LIVE
        )
        assertEquals(
            "http://dispatcharr.example/live/user/secret/191719.ts",
            LiveStreamUrl.playable(channel, playlist)
        )
        assertTrue(DispatcharrLive.stayOnHost("http://dispatcharr.example/live/user/secret/191719.ts"))
        assertFalse(LiveHop.shouldProbe("http://dispatcharr.example/live/user/secret/191719.ts"))
    }

    @Test
    fun walksTheNextDispatcharrStreamThroughTheCloud() {
        DispatcharrLive.seed(
            playlist,
            detected = true,
            access = null,
            map = mapOf("191719" to "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")
        )
        var walkedId = ""
        DispatcharrLive.cloudWalk = { _, channel ->
            walkedId = channel.id
            true
        }
        val channel = Channel(
            id = "191719",
            name = "ESPN 2",
            streamUrl = "http://dispatcharr.example/live/user/secret/191719.ts",
            kind = ContentKind.LIVE
        )
        assertTrue(DispatcharrLive.walk(channel, playlist))
        assertEquals("191719", walkedId)
    }
}
