package com.olympus.iptv.playlist

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LiveHopTest {
    @Before
    fun reset() {
        LiveHop.clear()
        LiveHop.client = LiveHop.ProbeClient { url ->
            when {
                url.contains("dispatcharr.example") ->
                    LiveHop.Probe(302, "http://provider.example/live/user/secret/422124.ts")
                else -> LiveHop.Probe(200, null)
            }
        }
    }

    @After
    fun restore() {
        LiveHop.clear()
        LiveHop.resetClient()
    }

    @Test
    fun resolvesDispatcharrRedirectToProvider() {
        val request = "http://dispatcharr.example/live/user/secret/191719.ts"
        assertEquals(
            "http://provider.example/live/user/secret/422124.ts",
            LiveHop.resolve(request)
        )
        assertEquals(
            "http://provider.example/live/user/secret/422124.ts",
            LiveHop.ready(request)
        )
    }

    @Test
    fun stopsAfterLeavingDispatcharrWithoutOpeningProvider() {
        var probes = 0
        LiveHop.client = LiveHop.ProbeClient { url ->
            probes += 1
            if (url.contains("dispatcharr.example")) {
                LiveHop.Probe(302, "http://provider.example/live/user/secret/422124.ts")
            } else {
                error("provider stream should not be opened during hop resolve")
            }
        }
        val request = "http://dispatcharr.example/live/user/secret/191719.ts"
        assertEquals(
            "http://provider.example/live/user/secret/422124.ts",
            LiveHop.resolve(request)
        )
        assertEquals(1, probes)
    }

    @Test
    fun keepsDirectProviderUrlWhenNoRedirect() {
        LiveHop.client = LiveHop.ProbeClient { LiveHop.Probe(200, null) }
        val request = "http://provider.example/live/user/secret/422124.ts"
        assertEquals(request, LiveHop.resolve(request))
        assertFalse(LiveHop.ready(request).contains("dispatcharr"))
    }

    @Test
    fun joinsRelativeRedirectsAndIgnoresNonLiveUrls() {
        assertEquals(
            "http://dispatcharr.example/proxy/live.ts",
            LiveHop.absoluteLocation(
                "http://dispatcharr.example/live/user/secret/1.ts",
                "/proxy/live.ts"
            )
        )
        assertTrue(LiveHop.shouldProbe("http://dispatcharr.example/live/user/secret/1.ts"))
        assertFalse(LiveHop.shouldProbe("http://cdn.example/movie/user/secret/9.mp4"))
        assertEquals(
            "http://cdn.example/movie/user/secret/9.mp4",
            LiveHop.resolve("http://cdn.example/movie/user/secret/9.mp4")
        )
    }

    @Test
    fun shortWaitFallsBackToOriginalUrl() {
        LiveHop.client = LiveHop.ProbeClient { url ->
            if (url.contains("dispatcharr.example")) {
                Thread.sleep(250L)
                LiveHop.Probe(302, "http://provider.example/live/user/secret/422124.ts")
            } else {
                LiveHop.Probe(200, null)
            }
        }
        val request = "http://dispatcharr.example/live/user/secret/191719.ts"
        assertEquals(request, LiveHop.resolve(request, waitMs = 20L))
        val deadline = System.currentTimeMillis() + 1_000L
        while (System.currentTimeMillis() < deadline &&
            LiveHop.ready(request) == request
        ) {
            Thread.sleep(20L)
        }
        assertEquals(
            "http://provider.example/live/user/secret/422124.ts",
            LiveHop.ready(request)
        )
    }

    @Test
    fun invalidateDropsResolvedProviderUrl() {
        val request = "http://dispatcharr.example/live/user/secret/191719.ts"
        LiveHop.resolve(request)
        LiveHop.invalidate(request)
        assertEquals(request, LiveHop.ready(request))
    }
}
