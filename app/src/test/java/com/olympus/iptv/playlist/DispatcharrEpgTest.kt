package com.olympus.iptv.playlist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DispatcharrEpgTest {
    @Test
    fun parsesGridProgrammesByTvgId() {
        val body = """
            {"data":[
              {
                "id":"1",
                "start_time":"2026-12-30T15:00:00Z",
                "end_time":"2026-12-30T16:00:00Z",
                "title":"Evening News",
                "description":"Headlines",
                "tvg_id":"nbc.us"
              }
            ]}
        """.trimIndent()
        val parsed = DispatcharrEpg.parse(body)
        val programs = parsed["nbc.us"].orEmpty()
        assertEquals(1, programs.size)
        assertEquals("Evening News", programs[0].title)
        assertEquals("Headlines", programs[0].description)
        assertTrue(programs[0].endMillis > programs[0].startMillis)
    }

    @Test
    fun fetchGridAsksForTheMappedChannelIds() {
        var asked = ""
        DispatcharrClient.http = DispatcharrClient.HttpCall { method, url, _, bearer ->
            asked = "$method $url $bearer"
            DispatcharrClient.Reply(
                200,
                """{"data":[{"start_time":"2026-12-30T15:00:00Z","end_time":"2026-12-30T16:00:00Z","title":"News","tvg_id":"nbc.us"}]}""",
                "application/json"
            )
        }
        try {
            val body = DispatcharrClient.fetchGrid(
                "http://dispatcharr.example",
                "token",
                listOf("12", "34")
            )
            assertEquals(
                "GET http://dispatcharr.example/api/epg/grid/?channel_ids=12,34 token",
                asked
            )
            assertEquals("News", DispatcharrEpg.parse(body.orEmpty())["nbc.us"]?.first()?.title)
        } finally {
            DispatcharrClient.resetHttp()
        }
    }
}
