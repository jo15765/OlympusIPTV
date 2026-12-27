package com.olympus.iptv.playlist

import com.olympus.iptv.data.NameImages
import java.util.Locale

object TwentyFourSeven {
    const val GROUP_ID = "__247__"
    const val GROUP_NAME = "24/7 Channels"

    private val tokenRegex = Regex("""(?<!\d)24\s*[/\-xX／⁄\\]\s*7(?!\d)""")
    private val bracketedTokenRegex = Regex("""[\[\(\{]\s*24\s*[/\-xX]\s*7\s*[\]\)\}]""")
    private val leadingBracketRegex = Regex("""^(?:\[[^\]]*\]|\([^\)]*\)|\{[^\}]*\})\s*[:|\-–—/•★*·]*\s*""")
    private val leadingCountryOrTagRegex = Regex(
        """^(?:USA|US|U\.S\.A?\.?|UK|U\.K\.?|CA|CAN|AU|AUS|NZ|IE|EN|ENG|VIP|FHD|UHD|HD|SD|4K|RAW|HEVC|H\.?265|60FPS|LIVE)\s*(?:[:|\-–—/•★*·]+\s*|\s+)(?=\S)""",
        RegexOption.IGNORE_CASE
    )
    private val leadingNoiseRegex = Regex("""^[\s:|\-–—/•★*·.,_]+""")
    private val trailingNoiseRegex = Regex("""[\s:|\-–—/•★*·]+$""")
    private val multiSpaceRegex = Regex("""\s{2,}""")
    private val leftoverColonRegex = Regex("""\s*:\s*""")
    private val leftoverPipeRegex = Regex("""\s*\|\s*""")
    private val leftoverDashRegex = Regex("""\s+[-–—]\s*|\s*[-–—]\s+""")

    const val SQL_MATCH =
        "(name LIKE '%24/7%' OR name LIKE '%24-7%' OR name LIKE '%24x7%' OR name LIKE '%24X7%' " +
            "OR IFNULL(group_title, '') LIKE '%24/7%' OR IFNULL(group_title, '') LIKE '%24-7%' " +
            "OR IFNULL(group_title, '') LIKE '%24x7%' OR IFNULL(group_title, '') LIKE '%24X7%')"

    fun is247(text: String?): Boolean = !text.isNullOrBlank() && tokenRegex.containsMatchIn(text)

    fun is247(name: String?, groupTitle: String?): Boolean = is247(name) || is247(groupTitle)

    fun mergesCategory(label: String?): Boolean =
        is247(label) && label?.contains("vod", ignoreCase = true) != true

    fun mergesChannel(name: String?, groupTitle: String?): Boolean {
        if (is247(groupTitle) && groupTitle?.contains("vod", ignoreCase = true) == true) return false
        return is247(name, groupTitle)
    }

    fun listingTitle(rawName: String): String {
        var s = NameImages.strip(rawName).trim()
        if (s.isEmpty()) return rawName.trim()
        s = bracketedTokenRegex.replace(s, " ")
        s = tokenRegex.replace(s, " ")
        s = leftoverColonRegex.replace(s, ": ")
        s = leftoverPipeRegex.replace(s, " | ")
        s = leftoverDashRegex.replace(s, " - ")
        s = leadingNoiseRegex.replace(s, "")
        s = trailingNoiseRegex.replace(s, "")
        s = multiSpaceRegex.replace(s, " ").trim()
        s = s.trim(' ', '|', ':', '-', '–', '—', '/', '•', '·')
        s = multiSpaceRegex.replace(s, " ").trim()
        return s.ifBlank { rawName.trim() }
    }

    fun fallbackProgram(
        name: String,
        groupTitle: String?,
        now: Long = System.currentTimeMillis()
    ): com.olympus.iptv.data.EpgProgram? {
        if (!is247(name, groupTitle)) return null
        val title = listingTitle(name)
        if (title.isBlank()) return null
        val start = now - (now % 3_600_000L)
        return com.olympus.iptv.data.EpgProgram(title, start, start + 3_600_000L)
    }

    fun fallbackNowNext(
        channel: com.olympus.iptv.data.Channel,
        now: Long = System.currentTimeMillis()
    ): com.olympus.iptv.data.EpgNowNext? {
        val program = fallbackProgram(channel.name, channel.groupTitle, now) ?: return null
        return com.olympus.iptv.data.EpgNowNext(now = program)
    }

    fun withFallback(
        channel: com.olympus.iptv.data.Channel,
        epg: com.olympus.iptv.data.EpgNowNext,
        now: Long = System.currentTimeMillis()
    ): com.olympus.iptv.data.EpgNowNext {
        if (epg.hasReadyListing()) return epg
        return fallbackNowNext(channel, now) ?: epg
    }

    fun displayTitle(channel: com.olympus.iptv.data.Channel, listing: String?): String {
        val raw = listing?.trim().orEmpty()
        if (!is247(channel.name, channel.groupTitle)) return raw
        val fallback = listingTitle(channel.name)
        if (raw.isEmpty() ||
            raw.equals(channel.name.trim(), ignoreCase = true) ||
            raw.equals(fallback, ignoreCase = true)
        ) {
            return fallback
        }
        if (is247(raw) &&
            com.olympus.iptv.data.NameStrip.isChannelNameListing(raw, channel.name, channel.groupTitle)
        ) {
            return fallback
        }
        return raw
    }

    fun sortKey(rawName: String): String {
        var s = NameImages.strip(rawName).trim()
        if (s.isEmpty()) return rawName.trim().lowercase(Locale.US)

        s = bracketedTokenRegex.replace(s, " ")
        s = tokenRegex.replace(s, " ")

        repeat(4) {
            val before = s
            s = leadingNoiseRegex.replace(s, "")
            s = leadingBracketRegex.replace(s, "")
            s = leadingNoiseRegex.replace(s, "")
            val stripped = leadingCountryOrTagRegex.replace(s, "")
            if (stripped.isNotBlank()) s = stripped
            s = leadingNoiseRegex.replace(s, "")
            if (s == before) return@repeat
        }

        s = trailingNoiseRegex.replace(s, "")
        s = multiSpaceRegex.replace(s, " ").trim()
        return (if (s.isNotBlank()) s else rawName.trim()).lowercase(Locale.US)
    }
}
