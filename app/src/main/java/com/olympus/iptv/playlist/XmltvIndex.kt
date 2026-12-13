package com.olympus.iptv.playlist

import com.olympus.iptv.data.Channel
import com.olympus.iptv.data.EpgProgram
import com.olympus.iptv.data.NameStrip
import java.util.IdentityHashMap

object XmltvIndex {
    private val spaces = Regex("\\s+")
    private val streamIdAtStart = Regex("^I?(\\d{1,10})(?:\\.|$)")
    private val marks = Regex("[^a-z0-9]+")
    private val countryPrefix = Regex("^[a-z]{2,3}[:|]\\s*")
    private val countrySuffix = Regex("\\.(us|uk|ca|au|mx|de|fr|es|it)$")
    private val skipTokens = setOf(
        "usa", "us", "uk", "hd", "sd", "fhd", "uhd", "4k", "tv", "live", "plus",
        "the", "and", "for", "channel", "network"
    )
    private val qualitySuffixes = listOf("uhd", "fhd", "hdr", "hevc", "1080", "720", "hd", "sd", "4k", "8k")
    private val regionSuffixes = listOf("east", "west", "usa", "uk")
    private const val MIN_SCORE = 16

    fun foldKey(value: String): String = value.trim().lowercase().replace(spaces, " ")

    fun streamId(value: String): String? =
        streamIdAtStart.find(value.trim())?.groupValues?.get(1)

    fun compact(value: String): String = normalize(value).replace(" ", "")

    fun normalize(value: String): String {
        var s = foldKey(DummyEpg.stripChannelNumber(value))
        s = countryPrefix.replace(s, "")
        s = countrySuffix.replace(s, "")
        s = s.replace(marks, " ").replace(spaces, " ").trim()
        return s
    }

    fun expand(
        programmes: Map<String, List<EpgProgram>>,
        aliases: Map<String, String>
    ): Map<String, List<EpgProgram>> {
        if (programmes.isEmpty()) return programmes
        val out = HashMap<String, List<EpgProgram>>(programmes.size * 3)
        fun put(key: String, programs: List<EpgProgram>) {
            if (key.isBlank() || programs.isEmpty()) return
            out.putIfAbsent(key, programs)
            out.putIfAbsent(foldKey(key), programs)
            streamId(key)?.let { out.putIfAbsent(it, programs) }
            val compactKey = compact(key)
            if (compactKey.length in 3..48) out.putIfAbsent(compactKey, programs)
        }
        for ((id, programs) in programmes) put(id, programs)
        for ((alias, id) in aliases) {
            val programs = programmes[id] ?: continue
            put(alias, programs)
        }
        return out
    }

    private class Entry(
        val programs: List<EpgProgram>,
        val compacts: List<String>,
        val tokens: Set<String>
    )

    class Guide private constructor(
        val programmes: Map<String, List<EpgProgram>>,
        val folded: Map<String, List<EpgProgram>>,
        private val byCompact: Map<String, List<EpgProgram>>,
        private val byStem: Map<String, List<EpgProgram>>,
        private val entries: List<Entry>
    ) {
        val size: Int get() = programmes.size

        private val entriesByCompact: Map<String, List<Entry>> by lazy {
            val out = HashMap<String, ArrayList<Entry>>()
            for (entry in entries) {
                for (compactKey in entry.compacts) out.getOrPut(compactKey) { ArrayList() }.add(entry)
            }
            out
        }

        private val entriesByToken: Map<String, List<Entry>> by lazy {
            val out = HashMap<String, ArrayList<Entry>>()
            for (entry in entries) {
                for (token in entry.tokens) {
                    if (token.length >= 4) out.getOrPut(token) { ArrayList() }.add(entry)
                }
            }
            out
        }

        fun byExact(id: String?): List<EpgProgram> {
            val key = id?.trim().orEmpty()
            if (key.isEmpty()) return emptyList()
            return programmes[key] ?: folded[key] ?: folded[foldKey(key)].orEmpty()
        }

        fun sampleKeys(): String = programmes.keys.take(6).joinToString(",")

        fun programmesFor(channel: Channel): List<EpgProgram> {
            val keys = keysFor(channel)
            for (key in keys) {
                val hit = programmes[key] ?: folded[key] ?: folded[foldKey(key)]
                if (!hit.isNullOrEmpty()) return hit
            }
            val wantCompacts = LinkedHashSet<String>()
            for (key in keys) {
                val compactKey = compact(key)
                if (compactKey.length < 3) continue
                wantCompacts.add(compactKey)
                val stemmed = stem(compactKey)
                if (stemmed.length >= 3) wantCompacts.add(stemmed)
                val hit = byCompact[compactKey] ?: byStem[compactKey] ?: byStem[stemmed]
                if (!hit.isNullOrEmpty()) return hit
            }
            if (entries.isEmpty()) return emptyList()
            val wantTokens = tokensIn(keys.joinToString(" ")).toSet()
            val byName = HashMap<Entry, Int>()
            for (compactKey in wantCompacts) {
                val posting = entriesByCompact[compactKey] ?: continue
                val gain = 1000 + compactKey.length
                for (entry in posting) {
                    if ((byName[entry] ?: 0) < gain) byName[entry] = gain
                }
            }
            val byWords = HashMap<Entry, Int>()
            for (token in wantTokens) {
                if (token.length < 4) continue
                val posting = entriesByToken[token] ?: continue
                val gain = token.length * token.length
                for (entry in posting) {
                    if (entry in byName) continue
                    byWords[entry] = (byWords[entry] ?: 0) + gain
                }
            }
            var best: List<EpgProgram>? = null
            var bestScore = 0
            var ties = 0
            for ((entry, score) in byName.entries + byWords.entries) {
                if (score < MIN_SCORE) continue
                when {
                    score > bestScore -> {
                        bestScore = score
                        best = entry.programs
                        ties = 1
                    }
                    score == bestScore && entry.programs !== best -> ties += 1
                }
            }
            if (ties != 1) return emptyList()
            return best.orEmpty()
        }

        companion object {
            val EMPTY = Guide(emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyList())

            fun from(map: Map<String, List<EpgProgram>>, indexNames: Boolean = true): Guide {
                if (map.isEmpty()) return EMPTY
                val folded = HashMap<String, List<EpgProgram>>(map.size)
                for ((key, programs) in map) folded.putIfAbsent(key.lowercase(), programs)
                if (!indexNames) {
                    return Guide(map, folded, emptyMap(), emptyMap(), emptyList())
                }
                return Guide(
                    programmes = map,
                    folded = folded,
                    byCompact = uniqueMapped(map) { compact(it) },
                    byStem = uniqueMapped(map) { stem(compact(it)) },
                    entries = entriesFrom(map)
                )
            }
        }
    }

    fun uniqueTokens(folded: Map<String, List<EpgProgram>>): Map<String, List<EpgProgram>> {
        if (folded.isEmpty()) return emptyMap()
        val buckets = HashMap<String, ArrayList<List<EpgProgram>>>()
        for ((key, programs) in folded) {
            for (token in tokensIn(key)) {
                buckets.getOrPut(token) { ArrayList() }.add(programs)
            }
        }
        return uniqueHits(buckets)
    }

    fun keysFor(channel: Channel): List<String> {
        val out = LinkedHashSet<String>()
        fun add(raw: String?) {
            val value = raw?.trim().orEmpty()
            if (value.isEmpty()) return
            if (NameStrip.isDummyEpgId(value)) return
            out.add(value)
            out.add(foldKey(value))
            streamId(value)?.let { out.add(it) }
            val compactKey = compact(value)
            if (compactKey.length in 3..48) {
                out.add(compactKey)
                val stemmed = stem(compactKey)
                if (stemmed.length in 3..48) out.add(stemmed)
            }
            val normalized = normalize(value)
            if (normalized.length in 3..64) out.add(normalized)
        }
        add(channel.epgChannelId)
        add(channel.id)
        add(channel.name)
        add(NameStrip.shown(channel.name, channel.groupTitle))
        add(DummyEpg.stripChannelNumber(channel.name))
        add(NameStrip.inspect(channel.name, channel.groupTitle, channel.epgChannelId).cleanChannel)
        return out.toList()
    }

    fun programmes(
        xmltv: Map<String, List<EpgProgram>>,
        folded: Map<String, List<EpgProgram>>,
        channel: Channel,
        tokens: Map<String, List<EpgProgram>> = emptyMap()
    ): List<EpgProgram> {
        return Guide.from(xmltv).programmesFor(channel)
    }

    private fun entriesFrom(source: Map<String, List<EpgProgram>>): List<Entry> {
        val grouped = IdentityHashMap<List<EpgProgram>, ArrayList<String>>()
        for ((key, programs) in source) {
            grouped.getOrPut(programs) { ArrayList() }.add(key)
        }
        val out = ArrayList<Entry>(grouped.size)
        for ((programs, names) in grouped) {
            val compacts = names.map { compact(it) }.filter { it.length in 3..48 }.distinct()
            val tokens = names.flatMap { tokensIn(it) }.toSet()
            out.add(Entry(programs, compacts, tokens))
        }
        return out
    }

    private fun uniqueMapped(
        source: Map<String, List<EpgProgram>>,
        keyFn: (String) -> String
    ): Map<String, List<EpgProgram>> {
        if (source.isEmpty()) return emptyMap()
        val buckets = HashMap<String, ArrayList<List<EpgProgram>>>()
        for ((key, programs) in source) {
            val indexKey = keyFn(key)
            if (indexKey.length < 3) continue
            buckets.getOrPut(indexKey) { ArrayList() }.add(programs)
        }
        return uniqueHits(buckets)
    }

    private fun uniqueHits(buckets: Map<String, ArrayList<List<EpgProgram>>>): Map<String, List<EpgProgram>> {
        val out = HashMap<String, List<EpgProgram>>()
        for ((token, lists) in buckets) {
            val unique = lists.distinctBy { System.identityHashCode(it) }
            if (unique.size == 1) out[token] = unique[0]
        }
        return out
    }

    private fun stem(compact: String): String {
        var s = compact
        var changed = true
        while (changed && s.length > 3) {
            changed = false
            for (suffix in qualitySuffixes) {
                if (s.endsWith(suffix) && s.length - suffix.length >= 3) {
                    s = s.dropLast(suffix.length)
                    changed = true
                }
            }
            for (suffix in regionSuffixes) {
                if (s.endsWith(suffix) && s.length - suffix.length >= 3) {
                    s = s.dropLast(suffix.length)
                    changed = true
                }
            }
        }
        return s
    }

    private fun tokensIn(value: String): List<String> {
        return foldKey(value)
            .replace(marks, " ")
            .split(' ')
            .filter { it.length in 3..12 && it !in skipTokens }
    }
}
