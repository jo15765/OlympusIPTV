package com.olympus.iptv.playlist

import com.olympus.iptv.data.Channel
import com.olympus.iptv.data.EpgProgram
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

object ShowGuide {
    private val episode = Regex(
        """(?i)(?:S\s*\d{1,2}\s*[.\- ]?\s*E\s*\d{1,3}|\b\d{1,2}\s*x\s*\d{1,3}\b|(?:season|series)\s*\d{1,2}\s*(?:episode|ep\.?)\s*\d{1,3})"""
    )
    private val marker = Regex("""(?i)(?:(?<!\d)24\s*[/\-xX]\s*7(?!\d)|(?<![a-z0-9])cm(?![a-z0-9]))""")
    private val leadingMarks = Regex("""^[\s:|\-–—]+""")
    private val leadingBar = Regex("""^\|\s*""")
    private val suffix = Regex("""(?i)\s+(?:fhd|hd)$""")
    private val keyBreaks = Regex("[^a-z0-9]+")
    private val cache = ConcurrentHashMap<String, List<EpgProgram>>()

    fun isEpisode(title: String): Boolean = episode.containsMatchIn(title)

    /** First line of a guide description, when that line is the episode name. */
    fun episodeName(description: String?): String {
        val text = description?.replace("\r", "").orEmpty()
        val breakAt = text.indexOf('\n')
        if (breakAt < 0) return ""
        val line = text.substring(0, breakAt).trim()
        if (line.isEmpty() || line.length > 80) return ""
        if (line.startsWith("Episodes of ", ignoreCase = true)) return ""
        return line
    }

    fun episodeLine(program: EpgProgram): String {
        val title = program.title.trim()
        if (isEpisode(title) || isEpisode(program.guideTitle)) {
            return program.guideTitle.ifBlank { title }
        }
        val name = episodeName(program.description)
        if (name.isEmpty() || title.contains(name, ignoreCase = true)) return title
        return if (title.isEmpty()) name else "$title · $name"
    }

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

    /**
     * Episode line that can be drawn without a catalog search.
     * A saved match from an earlier search is reused. The search itself stays off this path.
     */
    fun dressLocal(
        playlistId: String,
        rows: List<Pair<Channel, List<EpgProgram>>>,
        now: Long = System.currentTimeMillis()
    ): List<Pair<Channel, List<EpgProgram>>> {
        if (rows.isEmpty()) return rows
        val out = ArrayList<Pair<Channel, List<EpgProgram>>>(rows.size)
        for ((channel, own) in rows) {
            if (own.any { isEpisode(it.title) || isEpisode(it.guideTitle) }) {
                out.add(channel to own)
                continue
            }
            if (TwentyFourSeven.is247(channel.name, channel.groupTitle) || airingEpisode(channel.name) != null) {
                out.add(channel to alignBinge(channel.name, own, now))
                continue
            }
            val show = bingeShowName(channel.name)
            val key = if (show == null) "" else showKey(show)
            val saved = if (key.isEmpty()) null else cache["$playlistId|$key"]
            if (saved != null && saved.isNotEmpty()) out.add(channel to saved) else out.add(channel to own)
        }
        return out
    }

    /** A 24/7 feed's current listing is the episode in its name, not another channel's schedule. */
    fun alignBinge(name: String, programs: List<EpgProgram>, now: Long = System.currentTimeMillis()): List<EpgProgram> {
        val own = airingEpisode(name)
            ?: bingeShowName(name)
            ?: com.olympus.iptv.data.NameStrip.shown(name).trim().ifBlank { return programs }
        val current = programs.firstOrNull { now >= it.startMillis && now < it.endMillis }
        if (current != null && sameListing(current, own)) return programs
        if (current != null && airingEpisode(name) == null && !com.olympus.iptv.data.NameStrip.isChannelNameListing(current.title, name)) {
            return programs
        }
        val start = current?.startMillis ?: now
        val end = current?.endMillis?.takeIf { it > start } ?: (start + 3_600_000L)
        val slot = EpgProgram(own, start, end)
        if (programs.isEmpty()) return listOf(slot)
        val out = ArrayList<EpgProgram>(programs.size)
        var placed = false
        for (program in programs) {
            if (program.endMillis <= start) {
                out.add(program)
            } else if (!placed && program.startMillis < end) {
                out.add(slot)
                placed = true
            } else if (program.startMillis >= end) {
                out.add(program)
            }
        }
        if (!placed) out.add(slot)
        return out
    }

    private fun sameListing(program: EpgProgram, own: String): Boolean {
        val shown = program.guideTitle.ifBlank { program.title }
        if (shown.equals(own, ignoreCase = true)) return true
        val ownCode = episodeCode(own) ?: return false
        val shownCode = episodeCode(shown) ?: return false
        return ownCode == shownCode
    }

    private fun episodeCode(text: String): String? {
        val match = episodeAt.find(text) ?: return null
        val season = (match.groupValues[1].ifEmpty { match.groupValues[3] }.ifEmpty { match.groupValues[5] }).toIntOrNull() ?: return null
        val number = (match.groupValues[2].ifEmpty { match.groupValues[4] }.ifEmpty { match.groupValues[6] }).toIntOrNull() ?: return null
        return "S${season.toString().padStart(2, '0')}E${number.toString().padStart(2, '0')}"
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
        val now = System.currentTimeMillis()
        for ((channel, own) in rows) {
            val at = result.size
            result.add(channel to own)
            if (TwentyFourSeven.is247(channel.name, channel.groupTitle)) {
                result[at] = channel to alignBinge(channel.name, own, now)
                continue
            }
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
