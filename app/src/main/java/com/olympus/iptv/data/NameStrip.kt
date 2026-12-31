package com.olympus.iptv.data

import com.olympus.iptv.playlist.DummyEpg

object NameStrip {
    data class StreamStatus(
        val cleanChannel: String,
        val airingEvent: String?,
        val isEventSlot: Boolean,
        val eventStartMs: Long,
        val eventEndMs: Long
    ) {
        fun isVisibleAt(now: Long): Boolean {
            if (!isEventSlot) return true
            if (eventStartMs == 0L) return false
            if (eventStartMs < 0L) return true
            return now >= (eventStartMs - PRE_EVENT_WINDOW_MS) && now < (eventEndMs + POST_EVENT_GRACE_MS)
        }
    }

    const val PRE_EVENT_WINDOW_MS = 90L * 60L * 1000L
    const val POST_EVENT_GRACE_MS = 30L * 60L * 1000L
    private const val DEFAULT_EVENT_DURATION_MS = 165L * 60L * 1000L
    private const val BASKETBALL_EVENT_DURATION_MS = 135L * 60L * 1000L
    private const val SOCCER_EVENT_DURATION_MS = 130L * 60L * 1000L
    private const val HIGH_SCHOOL_EVENT_DURATION_MS = 120L * 60L * 1000L
    private const val SHORT_EVENT_DURATION_MS = 90L * 60L * 1000L

    private val LEADING_REGION_PREFIX = Regex("^(?:[A-Z]{2,3}|INTL|LATAM|EURO|ENG|ESP|FRE|GER)\\s*[|:]\\s+", RegexOption.IGNORE_CASE)
    private val noEventPhrase = Regex("(?i)\\bno\\s+event\\b")
    private val listingBreaks = Regex("[^a-z0-9]+")
    private val networkWord = Regex("(?i)\\b(?:channel|network)\\b")
    private val callSign = Regex("\\b[KWNC][A-Z]{2,4}(?:-[A-Z0-9]+)?\\b")
    private val slotFeed = Regex(
        "(?i)\\b(?:friendly|fa cup|spfl|uefa/?fifa|scottish (?:cup|championship))\\b"
    )

    private fun stripLeadingRegionPrefix(text: String): String {
        val m = LEADING_REGION_PREFIX.find(text) ?: return text
        val rest = text.substring(m.range.last + 1).trimStart()
        return if (rest.contains(':') || rest.contains('|') || rest.contains('@')) rest else text
    }

    internal fun eventDurationMs(title: String?, rawChannel: String? = null): Long {
        val lower = "${title.orEmpty()} ${rawChannel.orEmpty()}".lowercase()
        return when {
            "press conference" in lower || "weigh-in" in lower || "weigh in" in lower || "open mic" in lower ->
                SHORT_EVENT_DURATION_MS
            "nfhs" in lower || "high school" in lower || "junior varsity" in lower || "sophomore" in lower || "freshman" in lower ->
                HIGH_SCHOOL_EVENT_DURATION_MS
            "dazn" in lower || "fanatiz" in lower || "soccer" in lower || "premier league" in lower ||
                "champions league" in lower || "mls" in lower || "nwsl" in lower || "efl" in lower ||
                "fa cup" in lower || "laliga" in lower || "serie a" in lower || "bundesliga" in lower ->
                SOCCER_EVENT_DURATION_MS
            "ncaab" in lower || "ncaaw" in lower || "basketball" in lower || "espn+" in lower || "disney+" in lower ->
                BASKETBALL_EVENT_DURATION_MS
            else -> DEFAULT_EVENT_DURATION_MS
        }
    }

    val sanitizeStreams = listOf(
        "USA", "US:", "HD", "GA | Atlanta |", "Big10+", "BLKET:", "DAZN US", "Dirtvision",
        "Disney+ Events", "ESPN+", "Fanatiz", "Flo Football", "Flo Racing", "Flo Sports",
        "Fox One", "MAX USA", "MLS", "MLS NEXT PRO", "The MW +", "The MW+", "NBA",
        "NCAA Baseball", "NCAAB", "NCAAW B", "NCAAF", "NFHS Network", "NFL Teams:",
        "NHL", "NHL:", "NJCAA Women's Basketball", "NWSL", "Paramount+", "Peacock",
        "Plex:", "SEC+ / Acc extra", "USA Soccer", "Stirr:", "Tubi:", "VIX PREMIUM DEPORTES",
        "WNBA", "Xumo:"
    )

    fun merge(current: List<String>?, extra: List<String>): List<String> {
        val out = ArrayList(current.orEmpty())
        for (token in extra) {
            if (out.none { it.equals(token, ignoreCase = true) }) out.add(token)
        }
        return out
    }

    private const val MARKS = ":|-–—[]()"
    private val spaces = Regex("\\s{2,}")
    private val CACHE_CAP = if (Runtime.getRuntime().maxMemory() <= 256L * 1024L * 1024L) 2_000 else 3_000
    private val shown = object : LinkedHashMap<String, String>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > CACHE_CAP
    }
    private val statusCache = object : LinkedHashMap<String, StreamStatus>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, StreamStatus>?): Boolean = size > CACHE_CAP
    }
    private val cacheLock = Any()
    private var cachedPlan: Plan? = null

    fun clearCaches() {
        synchronized(cacheLock) {
            shown.clear()
            statusCache.clear()
        }
    }

    private data class Plan(
        val prefixes: List<String>,
        val suffixes: List<String>,
        val marks: Set<Char>,
        val phrases: List<String>,
        val prefixWords: List<String>,
        val suffixWords: List<String>
    )

    fun hasShown(name: String): Boolean = name.isBlank() || synchronized(cacheLock) { shown.containsKey(name) }

    fun prepare(names: Collection<String>) {
        for (name in names) {
            if (synchronized(cacheLock) { shown.containsKey(name) }) continue
            shown(name)
        }
    }

    fun sanitizeRaw(raw: String): String {
        var s = raw.trim()
        if (s.isEmpty()) return s
        if (s.contains("group-title=") || s.contains("tvg-")) {
            val comma = s.lastIndexOf(',')
            if (comma >= 0 && comma + 1 < s.length) s = s.substring(comma + 1).trim()
        }
        var hasSup = false
        for (i in s.indices) {
            val code = s[i].code
            if (code in 0x02B0..0x02FF || code in 0x1D2C..0x1DBF || code in 0x2070..0x209F) {
                hasSup = true
                break
            }
        }
        if (!hasSup) return s
        val out = StringBuilder(s.length)
        for (i in s.indices) {
            val ch = s[i]
            val code = ch.code
            if (code !in 0x02B0..0x02FF && code !in 0x1D2C..0x1DBF && code !in 0x2070..0x209F) {
                out.append(ch)
            }
        }
        return out.toString().trim()
    }

    fun isDummyEpgId(epgChannelId: String?): Boolean {
        if (epgChannelId.isNullOrBlank()) return false
        return epgChannelId.contains("bossdummy", ignoreCase = true) ||
            epgChannelId.contains("noevent", ignoreCase = true) ||
            epgChannelId.contains("GlobalNewsDummy", ignoreCase = true)
    }

    fun isPlaceholderEvent(text: String?): Boolean {
        if (text.isNullOrBlank()) return true
        val t = text.trim()
        if (t.equals("NO EVENT", ignoreCase = true) ||
            t.equals("No EVENT Today", ignoreCase = true) ||
            t.equals("No Game Today", ignoreCase = true) ||
            t.equals("Signing Off", ignoreCase = true) ||
            t.equals("Channel Off Air", ignoreCase = true) ||
            t.equals("Ended", ignoreCase = true) ||
            t.equals("Streaming on this service", ignoreCase = true) ||
            t.equals("Check Fixtures", ignoreCase = true) ||
            t.equals("Off Air", ignoreCase = true) ||
            t.equals("TBA", ignoreCase = true) ||
            t.equals("TBD", ignoreCase = true) ||
            t.equals("No live event right now", ignoreCase = true) ||
            t.equals("No Broadcasting", ignoreCase = true)
        ) return true
        if (t.endsWith("No Broadcasting", ignoreCase = true)) return true
        if (t.startsWith("Sendepause", ignoreCase = true)) return true
        if (t.startsWith("Live in ", ignoreCase = true)) return true
        if (t.startsWith("Upcoming (", ignoreCase = true)) return true
        if (t.startsWith("Match ", ignoreCase = true) && t.length <= 10) return true
        if (t.startsWith("PSC Match ", ignoreCase = true) && t.length <= 14) return true
        val strippedSlot = t.trim(' ', '-', ':', '|', '–', '—')
        if (strippedSlot.isEmpty() || strippedSlot.all { it.isDigit() }) return true
        return false
    }

    fun isBlankListing(text: String?): Boolean {
        if (text.isNullOrBlank()) return true
        if (isPlaceholderEvent(text)) return true
        val trimmed = text.trim()
        val tail = trimmed.substringAfterLast(':').substringAfterLast('|').trim()
        if (tail.isNotEmpty() && !tail.equals(trimmed, ignoreCase = true) && isPlaceholderEvent(tail)) return true
        return trimmed.length <= 96 && noEventPhrase.containsMatchIn(trimmed)
    }

    fun isChannelNameListing(title: String?, channelName: String, groupTitle: String? = null): Boolean {
        if (title.isNullOrBlank() || isBlankListing(title)) return true
        val trimmed = title.trim()
        val raw = channelName.trim()
        if (trimmed.equals(raw, ignoreCase = true)) return true
        val shownName = shown(channelName, groupTitle).trim()
        if (shownName.isNotEmpty() && trimmed.equals(shownName, ignoreCase = true)) return true
        val clean = inspect(channelName, groupTitle).cleanChannel.trim()
        if (clean.isNotEmpty() && trimmed.equals(clean, ignoreCase = true)) return true
        val programWords = listingWords(trimmed)
        val channelWords = listingWords(shownName.ifBlank { raw })
        if (programWords.isEmpty()) return true
        if (channelWords.isEmpty()) return false
        return programWords.all { it in channelWords }
    }

    fun hasAiringListing(channel: Channel, programs: List<EpgProgram>): Boolean {
        if (programs.isEmpty()) return false
        val status = inspect(channel.name, channel.groupTitle, channel.epgChannelId)
        for (program in programs) {
            val title = program.title.trim()
            if (title.isEmpty() || isBlankListing(title)) continue
            if (status.isEventSlot) return true
            if (com.olympus.iptv.playlist.TwentyFourSeven.is247(channel.name, channel.groupTitle)) return true
            if (!isChannelNameListing(title, channel.name, channel.groupTitle)) return true
            if (isSeriesTitle(title, channel.name, channel.groupTitle)) return true
        }
        return false
    }

    fun isSeriesTitle(title: String?, channelName: String, groupTitle: String? = null): Boolean {
        if (title.isNullOrBlank() || isBlankListing(title)) return false
        if (!isChannelNameListing(title, channelName, groupTitle)) return false
        if (isAdultGroup(groupTitle)) return false
        if (isFeedOrStation(title) || isFeedOrStation(channelName)) return false
        val words = listingWords(title)
        if (isSingleShowGroup(groupTitle)) {
            return words.size >= 2 || title.any { it == '.' || it == '\'' }
        }
        return words.size >= 3
    }

    private fun isAdultGroup(groupTitle: String?): Boolean {
        val group = groupTitle?.trim().orEmpty()
        return group.contains("18+") || group.contains("adult", ignoreCase = true)
    }

    private fun isSingleShowGroup(groupTitle: String?): Boolean {
        val group = groupTitle?.trim().orEmpty()
        return group.contains("pluto", ignoreCase = true) ||
            group.contains("plex", ignoreCase = true) ||
            group.contains("amazon", ignoreCase = true) ||
            group.contains("sirius", ignoreCase = true)
    }

    private fun isFeedOrStation(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.contains('|')) return true
        if (networkWord.containsMatchIn(trimmed)) return true
        if (callSign.containsMatchIn(trimmed)) return true
        if (slotFeed.containsMatchIn(trimmed)) return true
        return false
    }

    private fun listingWords(value: String): Set<String> {
        val normalized = value.lowercase(java.util.Locale.US).replace(listingBreaks, " ").trim()
        if (normalized.isEmpty()) return emptySet()
        return normalized.split(' ').filter { it.length > 1 }.toHashSet()
    }

    fun inspect(
        rawChannel: String,
        groupTitle: String? = null,
        epgChannelId: String? = null,
        nowTitle: String? = null,
        nowStartMs: Long = 0L,
        nowEndMs: Long = 0L
    ): StreamStatus {
        val cacheable = nowTitle.isNullOrBlank() && nowStartMs == 0L && nowEndMs == 0L
        val cacheKey = if (cacheable) {
            if (epgChannelId.isNullOrBlank()) rawChannel else "$rawChannel\u0000$epgChannelId"
        } else null
        if (cacheKey != null) {
            synchronized(cacheLock) { statusCache[cacheKey] }?.let { return it }
        }
        val result = inspectUncached(rawChannel, groupTitle, epgChannelId, nowTitle, nowStartMs, nowEndMs)
        if (cacheKey != null) {
            synchronized(cacheLock) { statusCache[cacheKey] = result }
        }
        return result
    }

    private fun inspectUncached(
        rawChannel: String,
        groupTitle: String? = null,
        epgChannelId: String? = null,
        nowTitle: String? = null,
        nowStartMs: Long = 0L,
        nowEndMs: Long = 0L
    ): StreamStatus {
        val ch = sanitizeRaw(rawChannel)
        val cleanEpg = sanitizeRaw(nowTitle.orEmpty())

        val firstPipe = ch.indexOf('|')
        if (firstPipe in 1..4) {
            val secondPipe = ch.indexOf('|', firstPipe + 1)
            if (secondPipe > firstPipe + 1) {
                val state = ch.substring(0, firstPipe).trim()
                val city = ch.substring(firstPipe + 1, secondPipe).trim()
                val station = ch.substring(secondPipe + 1).trim()
                if (state.length == 2 && state[0].isUpperCase() && state[1].isUpperCase() && station.isNotEmpty()) {
                    val cleanCh = "$station ($city, $state)"
                    val airing = cleanEpg.takeIf { !isPlaceholderEvent(it) }?.let { stripChannelPrefixFromEpg(it, station) }
                    return StreamStatus(cleanCh, airing, isEventSlot = false, eventStartMs = 0L, eventEndMs = 0L)
                }
            }
        }

        val strippedCh = stripLeadingRegionPrefix(ch)
        val pipeAfterStrip = strippedCh.indexOf('|')
        val rawColonIdx = strippedCh.indexOf(':')
        val colonIdx = if (rawColonIdx > 0 &&
            rawColonIdx + 1 < strippedCh.length &&
            strippedCh[rawColonIdx - 1].isDigit() &&
            strippedCh[rawColonIdx + 1].isDigit()
        ) -1 else rawColonIdx
        val sepIdx = when {
            colonIdx > 0 && (pipeAfterStrip < 0 || colonIdx < pipeAfterStrip) -> colonIdx
            pipeAfterStrip > 0 -> pipeAfterStrip
            else -> -1
        }
        if (sepIdx > 0) {
            val left = strippedCh.substring(0, sepIdx).trim()
            val rightRaw = strippedCh.substring(sepIdx + 1).trim()
            val endsWithDigits = left.isNotEmpty() && left.last().isDigit() && left.any { it.isLetter() }
            val inlineStartMs = DummyEpg.parseEventStartMillis(rightRaw)
            if (endsWithDigits || inlineStartMs != null) {

                val atIdx = rightRaw.lastIndexOf('@')
                val inlineEvent = (if (atIdx > 0) rightRaw.substring(0, atIdx) else rightRaw)
                    .trim(' ', '-', ':', '|', '–', '—')
                val durationMs = eventDurationMs(inlineEvent, rawChannel)
                val parsedStart = inlineStartMs ?: nowStartMs
                val parsedEnd = when {
                    inlineStartMs != null && inlineStartMs > 0L -> inlineStartMs + durationMs
                    nowEndMs > parsedStart -> nowEndMs
                    parsedStart > 0L -> parsedStart + durationMs
                    else -> 0L
                }
                if (!isPlaceholderEvent(inlineEvent)) {
                    val cleanEvent = stripChannelPrefixFromEpg(inlineEvent, left)
                    val start = if (parsedStart > 0L) parsedStart else -1L
                    return StreamStatus(left, cleanEvent, isEventSlot = true, eventStartMs = start, eventEndMs = parsedEnd)
                }
                if (!isPlaceholderEvent(cleanEpg)) {
                    val event = stripChannelPrefixFromEpg(cleanEpg, left)
                    val start = if (parsedStart > 0L) parsedStart else -1L
                    return StreamStatus(left, event, isEventSlot = true, eventStartMs = start, eventEndMs = parsedEnd)
                }
                return StreamStatus(left, null, isEventSlot = true, eventStartMs = 0L, eventEndMs = 0L)
            } else if (isPlaceholderEvent(rightRaw)) {

                return StreamStatus(left, null, isEventSlot = true, eventStartMs = 0L, eventEndMs = 0L)
            } else {

                val cleanCh = rightRaw
                val explicitOffAir = cleanEpg.isNotEmpty() && isPlaceholderEvent(cleanEpg)
                val airing = if (isPlaceholderEvent(cleanEpg)) {
                    null
                } else {
                    stripChannelPrefixFromEpg(cleanEpg, cleanCh)
                }
                return StreamStatus(
                    cleanChannel = cleanCh,
                    airingEvent = airing,
                    isEventSlot = explicitOffAir,
                    eventStartMs = if (explicitOffAir) 0L else nowStartMs,
                    eventEndMs = if (explicitOffAir) 0L else nowEndMs
                )
            }
        }

        val bareStartMs = DummyEpg.parseEventStartMillis(ch)
        if (bareStartMs != null) {
            val atIdx = ch.lastIndexOf('@')
            val inlineEvent = (if (atIdx > 0) ch.substring(0, atIdx) else ch)
                .trim(' ', '-', ':', '|', '–', '—')
            val parsedEnd = if (nowEndMs > bareStartMs) nowEndMs else bareStartMs + DEFAULT_EVENT_DURATION_MS
            return StreamStatus(
                cleanChannel = inlineEvent.ifBlank { ch },
                airingEvent = inlineEvent.ifBlank { null },
                isEventSlot = true,
                eventStartMs = bareStartMs,
                eventEndMs = parsedEnd
            )
        }

        val explicitOffAir = cleanEpg.isNotEmpty() && isPlaceholderEvent(cleanEpg)
        val airing = if (isPlaceholderEvent(cleanEpg)) null else stripChannelPrefixFromEpg(cleanEpg, ch)
        return StreamStatus(
            cleanChannel = ch,
            airingEvent = airing,
            isEventSlot = explicitOffAir,
            eventStartMs = if (explicitOffAir) 0L else nowStartMs,
            eventEndMs = if (explicitOffAir) 0L else nowEndMs
        )
    }

    fun stripChannelPrefixFromEpg(epgTitle: String, cleanChannelName: String): String {
        val epg = epgTitle.trim()
        val ch = cleanChannelName.trim()
        if (epg.isEmpty() || ch.length < 3) return epg
        if (epg.length > ch.length + 2 && epg.regionMatches(0, ch, 0, ch.length, ignoreCase = true)) {
            val nextChar = epg[ch.length]
            if (!nextChar.isLetterOrDigit()) {
                val rest = epg.substring(ch.length).trimStart(' ', ':', '|', '-', '–', '—')
                if (rest.isNotBlank() && !rest.equals("Programming", ignoreCase = true) && !rest.equals("24/7", ignoreCase = true)) {
                    return rest
                }
            }
        }
        return epg
    }

    fun shown(name: String, groupTitle: String? = null): String {
        if (name.isBlank()) return name
        val cacheKey = if (groupTitle.isNullOrBlank()) name else "$groupTitle\u0000$name"
        synchronized(cacheLock) { shown[cacheKey] }?.let { return it }
        val status = inspect(name, groupTitle)
        val base = if (status.isEventSlot && !status.airingEvent.isNullOrBlank()) {
            "${status.cleanChannel}: ${status.airingEvent}"
        } else {
            status.cleanChannel
        }
        val clean = apply(base, sanitizeStreams, emptyList())
            .trim(' ', ':', '|', '-', '–', '—')
            .ifBlank { base.trim(' ', ':', '|', '-', '–', '—') }
            .ifBlank { name.trim(' ', ':', '|', '-', '–', '—') }
        synchronized(cacheLock) { shown[cacheKey] = clean }
        return clean
    }

    fun stripGroupAndNumber(name: String, groupTitle: String?): String {
        return shown(name, groupTitle)
    }

    fun tokens(raw: String): List<String> {
        val pieces = raw.split(',')
        return tokens(pieces.mapIndexed { index, part ->
            if (index > 0 && part.startsWith(" ")) part.drop(1) else part
        })
    }

    fun tokens(parts: List<String>?): List<String> {
        if (parts.isNullOrEmpty()) return emptyList()
        val seen = LinkedHashSet<String>()
        for (part in parts) {
            if (part.isEmpty()) continue
            if (seen.any { it.equals(part, ignoreCase = true) }) continue
            seen.add(part)
        }
        return seen.toList()
    }

    fun guideAliasKey(name: String): String {
        var text = name.trim()
        val prefix = LEADING_REGION_PREFIX.find(text)
        if (prefix != null) {
            val rest = text.substring(prefix.range.last + 1).trim()
            if (rest.isNotBlank()) text = rest
        }
        return text.lowercase(java.util.Locale.US).replace(Regex("\\s+"), " ")
    }

    fun apply(name: String, prefixes: List<String>, suffixes: List<String>): String {
        if (name.isBlank() || (prefixes.isEmpty() && suffixes.isEmpty())) return name
        val plan = plan(prefixes, suffixes)
        val marks = plan.marks
        val phrases = plan.phrases
        val prefixWords = plan.prefixWords
        val suffixWords = plan.suffixWords
        var current = name.trim()
        if (marks.isNotEmpty()) {
            val cleared = buildString(current.length) {
                for (ch in current) if (ch !in marks) append(ch)
            }.replace(spaces, " ").trim()
            if (cleared.isNotBlank()) current = cleared
        }
        if (phrases.isEmpty() && prefixWords.isEmpty() && suffixWords.isEmpty()) return current
        repeat(8) {
            var next = current
            for (token in phrases) next = cutPhrase(next, token)
            for (token in prefixWords) next = cutPrefix(next, token)
            for (token in suffixWords) next = cutSuffix(next, token)
            next = next.trim(' ', ':', '|', '-', '–', '—')
            if (next.isBlank() || next == current) return current.trim(' ', ':', '|', '-', '–', '—').ifBlank { current }
            current = next
        }
        return current.trim(' ', ':', '|', '-', '–', '—').ifBlank { current }
    }

    private fun plan(prefixes: List<String>, suffixes: List<String>): Plan {
        val current = cachedPlan
        if (current != null && current.prefixes == prefixes && current.suffixes == suffixes) return current
        val marks = LinkedHashSet<Char>()
        val phrases = ArrayList<String>()
        val prefixWords = ArrayList<String>()
        val suffixWords = ArrayList<String>()
        for (token in prefixes) sortToken(token, marks, phrases, prefixWords)
        for (token in suffixes) sortToken(token, marks, phrases, suffixWords)
        phrases.sortByDescending { it.length }
        prefixWords.sortByDescending { it.length }
        suffixWords.sortByDescending { it.length }
        return Plan(prefixes, suffixes, marks, phrases, prefixWords, suffixWords).also { cachedPlan = it }
    }

    private fun sortToken(
        token: String,
        marks: MutableSet<Char>,
        phrases: MutableList<String>,
        words: MutableList<String>
    ) {
        when {
            token.all { it in MARKS } -> token.forEach { marks.add(it) }
            token.any { !it.isLetterOrDigit() } -> phrases.add(token)
            else -> words.add(token)
        }
    }

    private fun cutPhrase(name: String, token: String): String {
        if (token.isEmpty() || name.length <= token.length) return name
        val needle = token.lowercase()
        val lower = name.lowercase()
        val startsWord = token.first().isLetterOrDigit()
        val endsWord = token.last().isLetterOrDigit()
        val out = StringBuilder()
        var index = 0
        var changed = false
        while (index < name.length) {
            val at = lower.indexOf(needle, index)
            if (at < 0) {
                out.append(name.substring(index))
                break
            }
            val before = if (at > 0) name[at - 1] else ' '
            val afterIndex = at + token.length
            val after = if (afterIndex < name.length) name[afterIndex] else ' '
            if ((startsWord && before.isLetterOrDigit()) || (endsWord && after.isLetterOrDigit())) {
                out.append(name.substring(index, at + 1))
                index = at + 1
                continue
            }
            out.append(name.substring(index, at))
            index = afterIndex
            changed = true
        }
        val result = out.toString()
        return if (changed && result.isNotBlank()) result else name
    }

    private fun cutPrefix(name: String, token: String): String {
        if (token.isEmpty() || name.length <= token.length) return name
        if (!name.regionMatches(0, token, 0, token.length, ignoreCase = true)) return name
        if (token.last().isLetterOrDigit() && name[token.length].isLetterOrDigit()) return name
        val rest = name.substring(token.length)
        return if (rest.isBlank()) name else rest
    }

    private fun cutSuffix(name: String, token: String): String {
        if (token.isEmpty() || name.length <= token.length) return name
        val start = name.length - token.length
        if (!name.regionMatches(start, token, 0, token.length, ignoreCase = true)) return name
        if (token.first().isLetterOrDigit() && name[start - 1].isLetterOrDigit()) return name
        val head = name.substring(0, start)
        return if (head.isBlank()) name else head
    }
}

object ChannelNames {
    fun present(channel: Channel, config: LineupConfig): String {
        val override = config.channelNames?.get(channel.id)
        if (!override.isNullOrBlank()) {
            return NameStrip.apply(override, config.namePrefixes.orEmpty(), config.nameSuffixes.orEmpty())
        }
        val base = when {
            channel.kind == ContentKind.VOD || !channel.seriesId.isNullOrBlank() -> Titles.clean(channel.name)
            config.autoCleanNames == false -> channel.name
            else -> NameStrip.shown(channel.name, channel.groupTitle)
        }
        return NameStrip.apply(base, config.namePrefixes.orEmpty(), config.nameSuffixes.orEmpty())
    }
}
