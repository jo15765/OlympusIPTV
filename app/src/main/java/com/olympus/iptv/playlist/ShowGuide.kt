package com.olympus.iptv.playlist

import com.olympus.iptv.data.Channel
import com.olympus.iptv.data.EpgProgram
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

object ShowGuide {
    private val episode = Regex("""(?i)(?:S\s*\d+\s*[. ]\s*E\s*\d+|\b\d{1,2}x\d{1,3}\b)""")
    private val marker = Regex("""(?i)(?:(?<!\d)24\s*[/\-xX]\s*7(?!\d)|(?<![a-z0-9])cm(?![a-z0-9]))""")
    private val leadingMarks = Regex("""^[\s:|\-–—]+""")
    private val leadingBar = Regex("""^\|\s*""")
    private val suffix = Regex("""(?i)\s+(?:fhd|hd)$""")
    private val keyBreaks = Regex("[^a-z0-9]+")
    private val cache = ConcurrentHashMap<String, List<EpgProgram>>()

    fun isEpisode(title: String): Boolean = episode.containsMatchIn(title)

    private val episodeAt = Regex(
        """(?i)(?:S\s*(\d{1,2})\s*[. ]?\s*E\s*(\d{1,3})|(\d{1,2})\s*x\s*(\d{1,3})|(?:season|series)\s*(\d{1,2})\s*(?:episode|ep\.?)\s*(\d{1,3}))"""
    )

    fun bingeShowName(name: String): String? {
        val body = bingeBody(name) ?: return null
        val match = episodeAt.find(body)
        val show = if (match == null) body else body.substring(0, match.range.first)
        return show.trim(' ', '|', '-', ':', '–', '—').ifBlank { null }
    }

    /** `S03E12  Episode name` from a 24/7 or CM channel name, when the listing itself has none. */
    fun airingEpisode(name: String): String? {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return null
        val marked = marker.containsMatchIn(trimmed)
        val body = bingeBody(trimmed) ?: trimmed
        val match = episodeAt.find(body) ?: return null
        val worded = match.groupValues[1].isNotEmpty() || match.groupValues[5].isNotEmpty()
        if (!worded && !marked) return null
        val season = (match.groupValues[1].ifEmpty { match.groupValues[3] }.ifEmpty { match.groupValues[5] }).toIntOrNull() ?: return null
        val number = (match.groupValues[2].ifEmpty { match.groupValues[4] }.ifEmpty { match.groupValues[6] }).toIntOrNull() ?: return null
        val rest = body.substring(match.range.last + 1)
            .replace(leadingBar, "")
            .replace(suffix, "")
            .trim(' ', '|', '-', ':', '–', '—')
        val code = "S${season.toString().padStart(2, '0')}E${number.toString().padStart(2, '0')}"
        return if (rest.isBlank()) code else "$code  $rest"
    }

    private fun bingeBody(name: String): String? {
        val trimmed = name.trim()
        val mark = marker.find(trimmed) ?: return null
        val body = trimmed.substring(mark.range.last + 1)
            .replace(leadingMarks, "")
            .replace(leadingBar, "")
            .replace(suffix, "")
            .trim()
        return body.ifBlank { null }
    }

    fun decorate(
        db: CatalogDb,
        playlistId: String,
        rows: List<Pair<Channel, List<EpgProgram>>>
    ): List<Pair<Channel, List<EpgProgram>>> {
        if (rows.isEmpty()) return rows
        val result = ArrayList<Pair<Channel, List<EpgProgram>>>(rows.size)
        val pending = ArrayList<Int>()
        val shows = LinkedHashMap<String, String>()
        for ((channel, own) in rows) {
            val at = result.size
            result.add(channel to own)
            if (own.any { isEpisode(it.title) || isEpisode(it.guideTitle) }) continue
            if (airingEpisode(channel.name) != null) continue
            val show = bingeShowName(channel.name) ?: continue
            val key = showKey(show)
            if (key.isEmpty()) continue
            val saved = cache["$playlistId|$key"]
            if (saved != null) {
                if (saved.isNotEmpty()) result[at] = channel to saved
                continue
            }
            if (shows.size >= 24 && key !in shows) continue
            shows.putIfAbsent(key, show)
            pending.add(at)
        }
        if (pending.isEmpty()) return result
        val hitsByKey = HashMap<String, List<Channel>>(shows.size)
        val ids = ArrayList<String>()
        for ((key, show) in shows) {
            val hits = db.searchChannels(playlistId, CatalogDb.LIVE, show, 8).filter { hit ->
                showKey(hit.name) == key || showKey(bingeShowName(hit.name) ?: hit.name) == key
            }
            hitsByKey[key] = hits
            for (hit in hits) ids.add(hit.epgChannelId ?: hit.id)
        }
        val epg = if (ids.isEmpty()) emptyMap() else db.readEpgForChannels(playlistId, ids)
        val bestByKey = HashMap<String, List<EpgProgram>>(shows.size)
        for ((key, hits) in hitsByKey) {
            var best: List<EpgProgram> = emptyList()
            var bestCount = 0
            for (hit in hits) {
                val programs = epg[hit.epgChannelId ?: hit.id] ?: epg[hit.id] ?: continue
                val count = programs.count { isEpisode(it.title) || isEpisode(it.guideTitle) }
                if (count > bestCount) {
                    best = programs
                    bestCount = count
                }
            }
            bestByKey[key] = best
            cache["$playlistId|$key"] = best
        }
        for (at in pending) {
            val channel = result[at].first
            val show = bingeShowName(channel.name) ?: continue
            val best = bestByKey[showKey(show)] ?: continue
            if (best.isNotEmpty()) result[at] = channel to best
        }
        return result
    }

    private fun showKey(name: String): String =
        name.lowercase(Locale.US).replace(keyBreaks, "")
}
