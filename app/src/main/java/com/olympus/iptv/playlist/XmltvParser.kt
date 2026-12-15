package com.olympus.iptv.playlist

import android.util.Xml
import com.olympus.iptv.data.EpgProgram
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream

object XmltvParser {
    const val PAST_MS = 2L * 60L * 60L * 1000L
    const val FUTURE_MS = 48L * 60L * 60L * 1000L

    fun window(now: Long = System.currentTimeMillis()): Pair<Long, Long> =
        (now - PAST_MS) to (now + FUTURE_MS)

    fun keep(start: Long?, stop: Long?, windowStart: Long, windowEnd: Long): Boolean {
        if (start == null || stop == null) return false
        if (stop <= windowStart) return false
        if (start >= windowEnd) return false
        return true
    }

    fun parse(
        input: InputStream,
        windowStart: Long = window().first,
        windowEnd: Long = window().second,
        keepChannels: Set<String>? = null
    ): Map<String, List<EpgProgram>> {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(input, null)

        val result = linkedMapOf<String, MutableList<EpgProgram>>()
        val aliases = HashMap<String, String>()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name.equals("channel", ignoreCase = true)) {
                val id = parser.getAttributeValue(null, "id").orEmpty().trim()
                if (id.isNotEmpty()) {
                    aliases.putIfAbsent(id, id)
                    aliases.putIfAbsent(XmltvIndex.foldKey(id), id)
                    XmltvIndex.streamId(id)?.let { aliases.putIfAbsent(it, id) }
                }
                var inner = parser.next()
                while (!(inner == XmlPullParser.END_TAG && parser.name.equals("channel", ignoreCase = true))) {
                    if (inner == XmlPullParser.START_TAG && parser.name.equals("display-name", ignoreCase = true)) {
                        val label = parser.nextText().orEmpty().trim()
                        if (label.isNotEmpty() && id.isNotEmpty()) {
                            aliases.putIfAbsent(label, id)
                            aliases.putIfAbsent(XmltvIndex.foldKey(label), id)
                        }
                    } else if (inner == XmlPullParser.START_TAG) {
                        skip(parser)
                    }
                    inner = parser.next()
                }
            } else if (event == XmlPullParser.START_TAG && parser.name.equals("programme", ignoreCase = true)) {
                val channelId = parser.getAttributeValue(null, "channel").orEmpty()
                val start = EpgUtils.parseTimeToMillis(parser.getAttributeValue(null, "start"))
                val stop = EpgUtils.parseTimeToMillis(parser.getAttributeValue(null, "stop"))
                val streamKey = XmltvIndex.streamId(channelId)
                val wanted = keepChannels == null ||
                    channelId in keepChannels ||
                    XmltvIndex.foldKey(channelId) in keepChannels ||
                    (streamKey != null && streamKey in keepChannels)
                if (!wanted || !keep(start, stop, windowStart, windowEnd)) {
                    skip(parser)
                    event = parser.next()
                    continue
                }
                var title = ""
                var subtitle = ""
                var description: String? = null
                var onscreen = ""
                var xmltvNs = ""

                var inner = parser.next()
                while (!(inner == XmlPullParser.END_TAG && parser.name.equals("programme", ignoreCase = true))) {
                    if (inner == XmlPullParser.START_TAG) {
                        when (parser.name.lowercase()) {
                            "title" -> title = parser.nextText().orEmpty()
                            "sub-title" -> subtitle = parser.nextText().orEmpty()
                            "desc" -> description = parser.nextText()
                            "episode-num" -> {
                                val system = parser.getAttributeValue(null, "system").orEmpty()
                                val text = parser.nextText().orEmpty().trim()
                                when (system.lowercase()) {
                                    "onscreen" -> if (onscreen.isEmpty()) onscreen = text
                                    "xmltv_ns" -> if (xmltvNs.isEmpty()) xmltvNs = text
                                }
                            }
                            else -> skip(parser)
                        }
                    }
                    inner = parser.next()
                }

                val show = title.trim()
                val episode = episodeDetail(subtitle.trim(), onscreen, xmltvNs)
                val programTitle = when {
                    show.isNotEmpty() && episode.isNotEmpty() &&
                        !episode.equals(show, ignoreCase = true) &&
                        !com.olympus.iptv.data.NameStrip.isBlankListing(show) -> "$show · $episode"
                    !com.olympus.iptv.data.NameStrip.isBlankListing(show) -> show
                    episode.isNotEmpty() && !com.olympus.iptv.data.NameStrip.isBlankListing(episode) -> episode
                    !description.isNullOrBlank() && !com.olympus.iptv.data.NameStrip.isBlankListing(description) ->
                        description
                    else -> show
                }
                if (channelId.isNotBlank() && programTitle.isNotBlank() && start != null && stop != null) {
                    result.getOrPut(channelId) { mutableListOf() }.add(
                        EpgProgram(
                            title = programTitle.trim(),
                            startMillis = start,
                            endMillis = stop,
                            description = description?.trim()
                        )
                    )
                }
            }
            event = parser.next()
        }
        val programmes = result.mapValues { (_, list) -> list.sortedBy { it.startMillis } }
        return XmltvIndex.expand(programmes, aliases)
    }

    internal fun episodeDetail(subtitle: String, onscreen: String, xmltvNs: String): String {
        val code = seasonCode(onscreen, xmltvNs)
        if (code.isEmpty()) return subtitle
        if (subtitle.isEmpty()) return code
        if (subtitle.contains(code, ignoreCase = true)) return subtitle
        return "$code $subtitle"
    }

    private val onscreenCode = Regex("""(?i)S\s*(\d{1,2})\s*E\s*(\d{1,3})""")

    private fun seasonCode(onscreen: String, xmltvNs: String): String {
        val shown = onscreenCode.find(onscreen.trim())
        if (shown != null) {
            return formatCode(shown.groupValues[1], shown.groupValues[2])
        }
        val parts = xmltvNs.trim().split('.')
        if (parts.size < 2) return ""
        val season = parts[0].toIntOrNull() ?: return ""
        val episode = parts[1].toIntOrNull() ?: return ""
        if (season < 0 || episode < 0) return ""
        return formatCode((season + 1).toString(), (episode + 1).toString())
    }

    private fun formatCode(season: String, episode: String): String =
        "S${season.padStart(2, '0')}E${episode.padStart(2, '0')}"

    private fun skip(parser: XmlPullParser) {
        if (parser.eventType != XmlPullParser.START_TAG) return
        var depth = 1
        while (depth != 0) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> depth--
            }
        }
    }
}
