package com.olympus.iptv.data

import org.junit.Assert.assertEquals
import org.junit.Test

class NameStripGuideAliasTest {
    @Test
    fun usaPrefixMatchesTheBareFavoriteName() {
        assertEquals("sec network", NameStrip.guideAliasKey("SEC NETWORK"))
        assertEquals("sec network", NameStrip.guideAliasKey("USA | SEC Network"))
        assertEquals("accn", NameStrip.guideAliasKey("ACCN"))
        assertEquals("accn", NameStrip.guideAliasKey("USA | ACCN"))
    }
}
