package com.olympus.iptv.playlist

import com.olympus.iptv.data.Channel
import com.olympus.iptv.data.EpgProgram
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class XmltvIndexTest {
    @Test
    fun joinsStreamIdAndDisplayNameToProgrammes() {
        val programs = listOf(EpgProgram("Dateline NBC", 1L, 2L))
        val programmes = mapOf("NBC.us" to programs)
        val aliases = mapOf(
            "NBC  WXIA (Atlanta, GA)" to "NBC.us",
            "I183001.example.com" to "NBC.us"
        )
        val xmltv = XmltvIndex.expand(programmes, aliases)
        val folded = xmltv.mapKeys { it.key.lowercase() }
        val byName = Channel(
            id = "183001",
            name = "NBC  WXIA (Atlanta, GA)",
            streamUrl = "http://example.test/live"
        )
        val byId = Channel(
            id = "183001",
            name = "Something else",
            streamUrl = "http://example.test/live",
            epgChannelId = "NBC.us"
        )
        assertEquals("Dateline NBC", XmltvIndex.programmes(xmltv, folded, byName).first().title)
        assertEquals("Dateline NBC", XmltvIndex.programmes(xmltv, folded, byId).first().title)
        assertTrue(XmltvIndex.streamId("I183001.example.com") == "183001")
    }

    @Test
    fun joinsCallSignWhenEpgChannelIdIsMissing() {
        val programs = listOf(EpgProgram("Dateline NBC", 1L, 2L))
        val xmltv = XmltvIndex.expand(
            mapOf("NBC.us" to programs),
            mapOf("WXIA Atlanta" to "NBC.us")
        )
        val folded = xmltv.mapKeys { it.key.lowercase() }
        val tokens = XmltvIndex.uniqueTokens(folded)
        val channel = Channel(
            id = "999",
            name = "GA | Atlanta | NBC 11 WXIA",
            streamUrl = "http://example.test/live"
        )
        assertEquals(
            "Dateline NBC",
            XmltvIndex.programmes(xmltv, folded, channel, tokens).first().title
        )
    }

    @Test
    fun joinsUsPrefixAndHdSuffixToXmltvDisplayName() {
        val cnn = listOf(EpgProgram("Anderson Cooper 360", 1L, 2L))
        val tru = listOf(EpgProgram("Impractical Jokers", 1L, 2L))
        val espn = listOf(EpgProgram("SportsCenter", 1L, 2L))
        val espn2 = listOf(EpgProgram("NFL Live", 1L, 2L))
        val xmltv = XmltvIndex.expand(
            mapOf(
                "CNN.us" to cnn,
                "TruTV.us" to tru,
                "ESPN.us" to espn,
                "ESPN2.us" to espn2
            ),
            mapOf(
                "CNN" to "CNN.us",
                "TruTV East HD" to "TruTV.us",
                "ESPN" to "ESPN.us",
                "ESPN 2" to "ESPN2.us"
            )
        )
        val guide = XmltvIndex.Guide.from(xmltv)
        fun channel(id: String, name: String) = Channel(
            id = id,
            name = name,
            streamUrl = "http://example.test/live"
        )
        assertEquals("Anderson Cooper 360", guide.programmesFor(channel("1", "US: CNN HD")).first().title)
        assertEquals("Impractical Jokers", guide.programmesFor(channel("2", "US: truTV East")).first().title)
        assertEquals("SportsCenter", guide.programmesFor(channel("3", "US: ESPN")).first().title)
        assertEquals("NFL Live", guide.programmesFor(channel("4", "US: ESPN 2")).first().title)
    }

    @Test
    fun ambiguousNameStaysEmptyAndCallSignStillWins() {
        val fs1 = listOf(EpgProgram("NASCAR Race Hub", 1L, 2L))
        val fs2 = listOf(EpgProgram("Bundesliga Soccer", 1L, 2L))
        val katn = listOf(EpgProgram("Good Morning America", 1L, 2L))
        val guide = XmltvIndex.Guide.from(
            XmltvIndex.expand(
                mapOf("FS1.us" to fs1, "FS2.us" to fs2, "KATN.us" to katn),
                mapOf(
                    "Fox Sports 1" to "FS1.us",
                    "Fox Sports 2" to "FS2.us",
                    "KATN Fairbanks" to "KATN.us"
                )
            )
        )
        fun channel(id: String, name: String) = Channel(
            id = id,
            name = name,
            streamUrl = "http://example.test/live"
        )
        assertTrue(guide.programmesFor(channel("1", "Fox Sports")).isEmpty())
        assertEquals("NASCAR Race Hub", guide.programmesFor(channel("2", "US: Fox Sports 1 HD")).first().title)
        assertEquals(
            "Good Morning America",
            guide.programmesFor(channel("176750", "ABC KATN (Fairbanks, AL)")).first().title
        )
        assertTrue(guide.programmesFor(channel("4", "Totally Unrelated Channel")).isEmpty())
    }

    @Test
    fun exactEpgChannelIdIsOneToOne() {
        val cnn = listOf(EpgProgram("Anderson Cooper 360", 1L, 2L))
        val espn = listOf(EpgProgram("SportsCenter", 1L, 2L))
        val xmltv = XmltvIndex.expand(
            mapOf("CNN.us" to cnn, "ESPN.us" to espn),
            emptyMap()
        )
        val guide = XmltvIndex.Guide.from(xmltv)
        assertEquals("Anderson Cooper 360", guide.byExact("CNN.us").first().title)
        assertEquals("SportsCenter", guide.byExact("espn.us").first().title)
        assertTrue(guide.byExact("183114").isEmpty())
    }
}
