package com.olympus.iptv.sources

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

data class MusicCard(
    val title: String,
    val subtitle: String,
    val art: String,
    val videoId: String = "",
    val browseId: String = "",
    val params: String = ""
)

data class MusicShelf(val title: String, val cards: List<MusicCard>)

data class MusicFace(
    val moods: List<MusicCard> = emptyList(),
    val shelves: List<MusicShelf> = emptyList()
)

object YtmApi {
    private const val VERSION = "1.20251201.01.00"
    private const val AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"
    private val wideArt = Regex("=w\\d+-h\\d+")
    private val smallArt = Regex("=s\\d+")
    private const val HOLD_MS = 90_000L
    private val pages = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<MediaRow>>>()
    private val faces = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, MusicFace>>()

    fun home(): List<MediaRow> = page("home") { shelves(browse("FEmusic_home")) }

    fun charts(): List<MediaRow> = page("charts") { shelves(browse("FEmusic_charts")) }

    fun explore(): List<MediaRow> = page("explore") { shelves(browse("FEmusic_explore")) }

    fun radio(): List<MediaRow> = page("radio") { shelves(browse("FEmusic_moods_and_genres")) }

    /** New releases. Explore and charts load together, so a thin explore page does not add a second wait. */
    fun newer(): List<MediaRow> = page("new") {
        val explore = java.util.concurrent.CompletableFuture.supplyAsync {
            runCatching { explore() }.getOrDefault(emptyList())
        }
        val charts = java.util.concurrent.CompletableFuture.supplyAsync {
            runCatching { charts() }.getOrDefault(emptyList())
        }
        val found = explore.get()
        if (found.isNotEmpty()) found else charts.get()
    }

    fun search(query: String): List<MediaRow> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        return page("search:$trimmed") { songs(post("search", """{"query":${json(trimmed)}}""")) }
    }

    fun homeFace(): MusicFace = remember("face-home") {
        val home = java.util.concurrent.CompletableFuture.supplyAsync { browse("FEmusic_home") }
        val moodPage = java.util.concurrent.CompletableFuture.supplyAsync {
            runCatching { browse("FEmusic_moods_and_genres") }.getOrNull()
        }
        val root = runCatching { home.get() }.getOrNull()
        val parsed = moodPage.get()?.let { moodButtons(it) }.orEmpty()
            .ifEmpty { root?.let { moodButtons(it) }.orEmpty() }
        val moods = if (parsed.size >= defaultMoods().size) parsed else defaultMoods()
        MusicFace(moods, if (root == null) emptyList() else shelvesOf(root))
    }

    fun newFace(): MusicFace = remember("face-new") {
        val explore = java.util.concurrent.CompletableFuture.supplyAsync {
            runCatching { shelvesOf(browse("FEmusic_explore")) }.getOrDefault(emptyList())
        }
        val charts = java.util.concurrent.CompletableFuture.supplyAsync {
            runCatching { shelvesOf(browse("FEmusic_charts")) }.getOrDefault(emptyList())
        }
        val first = explore.get()
        MusicFace(shelves = if (first.isNotEmpty()) first else charts.get())
    }

    fun radioFace(): MusicFace = remember("face-radio") {
        MusicFace(shelves = shelvesOf(browse("FEmusic_moods_and_genres")))
    }

    fun openFace(id: String, params: String): MusicFace = remember("face:$id:$params") {
        val extra = if (params.isBlank()) {
            """{"browseId":${json(id)}}"""
        } else {
            """{"browseId":${json(id)},"params":${json(params)}}"""
        }
        faced(post("browse", extra))
    }

    fun searchFace(query: String): MusicFace {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return MusicFace()
        return remember("face-search:$trimmed") { faced(post("search", """{"query":${json(trimmed)}}""")) }
    }

    private fun remember(key: String, fetch: () -> MusicFace): MusicFace {
        val now = System.currentTimeMillis()
        val hit = faces[key]
        if (hit != null && now - hit.first < HOLD_MS) return hit.second
        val face = fetch()
        if (face.shelves.isNotEmpty() || face.moods.isNotEmpty()) {
            if (faces.size > 16) faces.clear()
            faces[key] = System.currentTimeMillis() to face
        }
        return face
    }

    private fun faced(root: JsonElement): MusicFace {
        val shelves = shelvesOf(root)
        if (shelves.isNotEmpty()) return MusicFace(shelves = shelves)
        val tracks = tracksOf(root)
        return if (tracks.isEmpty()) MusicFace() else MusicFace(shelves = listOf(MusicShelf("", tracks)))
    }

    private fun page(key: String, fetch: () -> List<MediaRow>): List<MediaRow> {
        val now = System.currentTimeMillis()
        val hit = pages[key]
        if (hit != null && now - hit.first < HOLD_MS) return hit.second
        val rows = fetch()
        if (pages.size > 12) pages.clear()
        pages[key] = System.currentTimeMillis() to rows
        return rows
    }

    @Volatile
    private var playbackAgent: String = AGENT

    fun playbackAgent(): String = playbackAgent

    @Volatile
    private var playbackArt: String? = null

    fun playbackArt(): String? = playbackArt

    fun audio(videoId: String): String {
        if (videoId.length != 11) throw SourceException("That song has no stream")
        val client = Client(
            "101",
            "1.02",
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
            """"clientName":"VISIONOS","clientVersion":"1.02","deviceMake":"Apple","deviceModel":"RealityDevice17,1","osName":"visionOS","osVersion":"26.5.23O471","platform":"MOBILE""""
        )
        var visitor = visitorId(false)
        var last = "YouTube Music did not return audio for that song"
        repeat(2) { attempt ->
            val root = runCatching { player(videoId, client, visitor) }.getOrElse {
                last = it.message ?: last
                null
            }
            val playlist = root?.let { hlsAudio(it) }
            if (!playlist.isNullOrBlank()) {
                playbackAgent = client.agent
                return playlist
            }
            val reason = root?.getAsJsonObject("playabilityStatus")?.get("reason")?.asString.orEmpty()
            if (reason.isNotBlank()) last = reason
            if (attempt == 0 && reason.contains("not a bot", ignoreCase = true)) {
                visitor = visitorId(true)
            }
        }
        throw SourceException(last)
    }

    private fun hlsAudio(root: JsonObject): String? {
        val status = root.getAsJsonObject("playabilityStatus")?.get("status")?.asString
        if (status != null && status != "OK") return null
        rememberArt(root)
        val master = root.getAsJsonObject("streamingData")?.get("hlsManifestUrl")?.asString
            ?: return null
        if (!master.startsWith("https://")) return null
        return master
    }

    private fun rememberArt(root: JsonObject) {
        val thumbs = root.getAsJsonObject("videoDetails")
            ?.getAsJsonObject("thumbnail")
            ?.getAsJsonArray("thumbnails") ?: return
        var best: String? = null
        var width = -1
        for (element in thumbs) {
            val item = element.asJsonObject
            val url = item.get("url")?.asString ?: continue
            val wide = item.get("width")?.asInt ?: 0
            if (wide >= width && url.startsWith("https://")) {
                width = wide
                best = url
            }
        }
        if (!best.isNullOrBlank()) playbackArt = best
    }

    @Volatile private var visitor: String? = null
    @Volatile private var visitorUntil = 0L

    private fun visitorId(force: Boolean): String? {
        val now = System.currentTimeMillis()
        if (!force && visitor != null && visitorUntil > now) return visitor
        val body = runCatching {
            Net.get(
                "https://www.youtube.com/sw.js_data?hl=en",
                mapOf(
                    "User-Agent" to "Mozilla/5.0 (Linux; Android 12; Android TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36",
                    "Referer" to "https://www.youtube.com/sw.js",
                    "Accept-Language" to "en-US,en;q=0.9"
                )
            )
        }.getOrNull()
        val found = body?.let { visitorFrom(it) }
        if (!found.isNullOrBlank()) {
            visitor = found
            visitorUntil = now + 60L * 60L * 1000L
        }
        return visitor
    }

    private fun visitorFrom(body: String): String? {
        var text = body.trimStart()
        if (text.startsWith(")]}'")) text = text.substring(4)
        val root = runCatching { JsonParser.parseString(text) }.getOrNull()?.takeIf { it.isJsonArray } ?: return null
        val value = runCatching {
            root.asJsonArray[0].asJsonArray[2].asJsonArray[0].asJsonArray[0].asJsonArray[13]
        }.getOrNull() ?: return null
        return value.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }
    }

    private fun player(videoId: String, client: Client, visitor: String?): JsonObject {
        val visitorField = if (visitor.isNullOrBlank()) "" else ""","visitorData":${json(visitor)}"""
        val body = """{"videoId":${json(videoId)},"contentCheckOk":true,"racyCheckOk":true,"context":{"client":{${client.fields},"hl":"en","gl":"US","userAgent":${json(client.agent)}$visitorField}},"playbackContext":{"contentPlaybackContext":{"html5Preference":"HTML5_PREF_WANTS"}}}"""
        val headers = linkedMapOf(
            "Origin" to "https://www.youtube.com",
            "Accept-Language" to "en-US,en;q=0.9",
            "User-Agent" to client.agent,
            "X-YouTube-Client-Name" to client.id,
            "X-YouTube-Client-Version" to client.version
        )
        if (!visitor.isNullOrBlank()) headers["X-Goog-Visitor-Id"] = visitor
        val text = Net.post(
            "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
            body,
            headers
        )
        return JsonParser.parseString(text).asJsonObject
    }

    private fun browse(id: String): JsonElement = post("browse", """{"browseId":${json(id)}}""")

    private fun post(endpoint: String, extra: String): JsonElement {
        val body = """{"context":{"client":{"clientName":"WEB_REMIX","clientVersion":"$VERSION","hl":"en","gl":"US"}},${extra.removePrefix("{").removeSuffix("}")}}"""
        val text = Net.post(
            "https://music.youtube.com/youtubei/v1/$endpoint?prettyPrint=false",
            body,
            mapOf(
                "Origin" to "https://music.youtube.com",
                "Referer" to "https://music.youtube.com/",
                "User-Agent" to AGENT,
                "X-YouTube-Client-Name" to "67",
                "X-YouTube-Client-Version" to VERSION
            )
        )
        return JsonParser.parseString(text)
    }

    private fun stream(videoId: String, client: Client): String? {
        val body = """{"videoId":${json(videoId)},"contentCheckOk":true,"racyCheckOk":true,"context":{"client":{${client.fields},"hl":"en","gl":"US","userAgent":${json(client.agent)}}},"playbackContext":{"contentPlaybackContext":{"html5Preference":"HTML5_PREF_WANTS"}}}"""
        val text = Net.post(
            "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
            body,
            mapOf(
                "Origin" to "https://www.youtube.com",
                "User-Agent" to client.agent,
                "X-YouTube-Client-Name" to client.id,
                "X-YouTube-Client-Version" to client.version
            )
        )
        val root = JsonParser.parseString(text).asJsonObject
        val status = root.getAsJsonObject("playabilityStatus")?.get("status")?.asString
        if (status != null && status != "OK") {
            val reason = root.getAsJsonObject("playabilityStatus")?.get("reason")?.asString
            throw SourceException(reason?.takeIf { it.isNotBlank() } ?: "YouTube Music did not return audio for that song")
        }
        val streaming = root.getAsJsonObject("streamingData") ?: return null
        val direct = bestAudio(streaming)
        if (direct != null) return direct
        return streaming.get("hlsManifestUrl")?.asString?.takeIf { it.startsWith("https://") }
    }

    private fun bestAudio(streaming: JsonObject): String? {
        var bestUrl: String? = null
        var bestRate = -1
        for (name in listOf("adaptiveFormats", "formats")) {
            val list = streaming.getAsJsonArray(name) ?: continue
            for (element in list) {
                val item = element.asJsonObject
                val mime = item.get("mimeType")?.asString.orEmpty()
                val url = item.get("url")?.asString ?: continue
                if (!url.startsWith("https://") || !mime.startsWith("audio/")) continue
                val rate = item.get("bitrate")?.asInt ?: 0
                val score = rate + if (mime.startsWith("audio/mp4")) 10_000_000 else 0
                if (score > bestRate) {
                    bestRate = score
                    bestUrl = url
                }
            }
        }
        return bestUrl
    }

    private fun songs(root: JsonElement): List<MediaRow> {
        val rows = ArrayList<MediaRow>(80)
        walk(root, rows, HashSet(), IntArray(1), 80)
        return rows
    }

    /** Home, New, and Radio are shelves: a title, then the songs under it. */
    private fun shelves(root: JsonElement): List<MediaRow> {
        val rows = ArrayList<MediaRow>(80)
        val seen = HashSet<String>()
        val songs = IntArray(1)
        collectShelves(root, rows, seen, songs)
        if (songs[0] == 0) return this.songs(root)
        return rows
    }

    private fun collectShelves(element: JsonElement, rows: ArrayList<MediaRow>, seen: HashSet<String>, songs: IntArray) {
        if (songs[0] >= 80) return
        when {
            element.isJsonObject -> {
                val obj = element.asJsonObject
                val carousel = childObject(obj, "musicCarouselShelfRenderer")
                val list = if (carousel == null) childObject(obj, "musicShelfRenderer") else null
                val shelf = carousel ?: list
                if (shelf != null) {
                    addShelf(shelf, carousel != null, rows, seen, songs)
                    return
                }
                for ((key, child) in obj.entrySet()) {
                    if (child.isJsonPrimitive || noise(key)) continue
                    collectShelves(child, rows, seen, songs)
                    if (songs[0] >= 80) return
                }
            }
            element.isJsonArray -> {
                for (child in element.asJsonArray) {
                    collectShelves(child, rows, seen, songs)
                    if (songs[0] >= 80) return
                }
            }
        }
    }

    private fun addShelf(shelf: JsonObject, carousel: Boolean, rows: ArrayList<MediaRow>, seen: HashSet<String>, songs: IntArray) {
        val title = shelfTitle(shelf, carousel)
        val headerAt = rows.size
        if (title.isNotBlank()) rows.add(MediaRow("section:$title", title, "", "section"))
        val before = songs[0]
        val contents = shelf.get("contents") ?: shelf
        walk(contents, rows, seen, songs, before + 16)
        if (songs[0] == before && headerAt < rows.size) rows.removeAt(headerAt)
    }

    private fun noise(key: String): Boolean =
        key == "responseContext" || key == "thumbnail" || key == "thumbnails" ||
            key == "trackingParams" || key == "playbackTracking" || key == "accessibility" || key == "menu"

    private fun shelvesOf(root: JsonElement): List<MusicShelf> {
        val out = ArrayList<MusicShelf>()
        collectFace(root, out)
        return out.filter { it.cards.isNotEmpty() }.take(12)
    }

    private fun collectFace(element: JsonElement, out: ArrayList<MusicShelf>) {
        if (out.size >= 12) return
        when {
            element.isJsonObject -> {
                val obj = element.asJsonObject
                val carousel = childObject(obj, "musicCarouselShelfRenderer")
                val list = if (carousel == null) {
                    childObject(obj, "musicShelfRenderer")
                        ?: childObject(obj, "musicPlaylistShelfRenderer")
                } else {
                    null
                }
                val shelf = carousel ?: list
                if (shelf != null) {
                    val cards = cardsOf(shelf.get("contents"))
                    if (cards.isNotEmpty()) out.add(MusicShelf(shelfTitle(shelf, carousel != null), cards.take(18)))
                    return
                }
                for ((key, child) in obj.entrySet()) {
                    if (child.isJsonPrimitive || noise(key)) continue
                    collectFace(child, out)
                    if (out.size >= 12) return
                }
            }
            element.isJsonArray -> {
                for (child in element.asJsonArray) {
                    collectFace(child, out)
                    if (out.size >= 12) return
                }
            }
        }
    }

    private fun cardsOf(contents: JsonElement?): List<MusicCard> {
        if (contents == null || !contents.isJsonArray) return emptyList()
        val cards = ArrayList<MusicCard>()
        val seen = HashSet<String>()
        for (child in contents.asJsonArray) {
            if (!child.isJsonObject) continue
            val obj = child.asJsonObject
            val item = childObject(obj, "musicTwoRowItemRenderer")
                ?: childObject(obj, "musicResponsiveListItemRenderer")
                ?: continue
            val card = cardOf(item) ?: continue
            val key = card.videoId.ifBlank { card.browseId + card.title }
            if (key.isNotBlank() && seen.add(key)) cards.add(card)
        }
        return cards
    }

    private fun tracksOf(root: JsonElement): List<MusicCard> {
        val cards = ArrayList<MusicCard>()
        val seen = HashSet<String>()
        fun walk(element: JsonElement) {
            if (cards.size >= 40) return
            when {
                element.isJsonObject -> {
                    val obj = element.asJsonObject
                    val item = childObject(obj, "musicResponsiveListItemRenderer")
                        ?: childObject(obj, "musicTwoRowItemRenderer")
                    if (item != null) {
                        val card = cardOf(item)
                        if (card != null && card.videoId.length == 11 && seen.add(card.videoId)) cards.add(card)
                        return
                    }
                    for ((key, child) in obj.entrySet()) {
                        if (child.isJsonPrimitive || noise(key)) continue
                        walk(child)
                        if (cards.size >= 40) return
                    }
                }
                element.isJsonArray -> {
                    for (child in element.asJsonArray) {
                        walk(child)
                        if (cards.size >= 40) return
                    }
                }
            }
        }
        walk(root)
        return cards
    }

    private fun cardOf(item: JsonObject): MusicCard? {
        val title = titleOf(item)?.trim().orEmpty()
        if (title.length < 2) return null
        val browse = browseOf(item)
        val video = videoId(item).orEmpty()
        if (video.isEmpty() && browse.first.isEmpty()) return null
        return MusicCard(title, artistOf(item), artOf(item), video, browse.first, browse.second)
    }

    private fun defaultMoods(): List<MusicCard> {
        val id = "FEmusic_moods_and_genres_category"
        val saved = listOf(
            "Chill" to "ggMPOg1uX1JOQWZFeDByc2Jm",
            "Christmas" to "ggMPOg1uXzQ2UUV2Um13S3Jn",
            "Commute" to "ggMPOg1uX044Z2o5WERLckpU",
            "Energize" to "ggMPOg1uX2lRZUZiMnNrQnJW",
            "Feel good" to "ggMPOg1uXzZQbDB5eThLRTQ3",
            "Focus" to "ggMPOg1uX0NvNGNhWThMYWRh",
            "Gaming" to "ggMPOg1uX3NmUVV4Vzl3WGQ0",
            "Hanukkah" to "ggMPOg1uX1hOSERQSk00VWpo",
            "Party" to "ggMPOg1uX2w1aW1CRDFTSUNo",
            "Romance" to "ggMPOg1uX1JCQnB2QXVYVEIz",
            "Sad" to "ggMPOg1uX3NISTh4UmtWcFgz",
            "Sleep" to "ggMPOg1uX1MxaFQ3Z0JMZkN4",
            "Workout" to "ggMPOg1uXzIxYkNac21YZ2Z0",
            "African" to "ggMPOg1uX0UzWGxlRE5jMDVk",
            "Arabic" to "ggMPOg1uX3VOQWxsblVZTFNE",
            "Blues" to "ggMPOg1uX2NXUkgxdW0zUHJp",
            "Bollywood & Indian" to "ggMPOg1uX2hacTRJOU5KcndD",
            "Brazilian" to "ggMPOg1uX3Vmb2NXbUdLcHNU",
            "Christian & gospel" to "ggMPOg1uX3E1VnpSRHhLVElG",
            "Classical" to "ggMPOg1uX1N4VmduTmdUR3dm",
            "Country & Americana" to "ggMPOg1uX1RXcFlyZEpRb1d3",
            "Dance & electronic" to "ggMPOg1uX1NPTld3SDN3WGs4",
            "Decades" to "ggMPOg1uX3NjZllsNGVEMkZo",
            "Family" to "ggMPOg1uXzMyY3J2SGM0bVh5",
            "Folk & acoustic" to "ggMPOg1uXzBTRFBmQ3N4b0R6",
            "Hip-hop" to "ggMPOg1uX01sVVAwVmNXcEIx",
            "Indie & alternative" to "ggMPOg1uX21NWWpBbU01SDgy",
            "J-Pop" to "ggMPOg1uXzAwSjVITDBZckJR",
            "Jazz" to "ggMPOg1uX3lPcDFRaE9wM1BS",
            "K-Pop" to "ggMPOg1uX0JrbjBDOFFPSzJW",
            "Latin" to "ggMPOg1uX29wWTRjMHV1dWN5",
            "Mandopop & cantopop" to "ggMPOg1uX2hXVUQwc0JTNXlE",
            "Metal" to "ggMPOg1uXzdlSXhKZ0hMV1Z4",
            "OPM" to "ggMPOg1uX2JScEx5R3J4bmp5",
            "Pop" to "ggMPOg1uX1BmNzc2V2p0YXJ5",
            "R&B & soul" to "ggMPOg1uX2JxQ2hxc2J5UFhR",
            "Reggae & caribbean" to "ggMPOg1uX1JUc2lFcDFuUUth",
            "Rock" to "ggMPOg1uXzJKTm5jUEZ5Uzlu",
            "Songwriters & producers" to "ggMPOg1uX0cyenN2blVadXBC",
            "Soundtracks & musicals" to "ggMPOg1uX2tWZXBsRm05cHNR"
        )
        return saved.map { (title, params) -> MusicCard(title, "", "", "", id, params) }
    }

    private fun moodButtons(root: JsonElement): List<MusicCard> {
        val moods = ArrayList<MusicCard>()
        val seen = HashSet<String>()
        fun add(title: String, id: String, params: String) {
            if (moods.size >= 48 || title.isBlank() || id.isBlank() || !seen.add(id)) return
            moods.add(MusicCard(title, "", "", "", id, params))
        }
        fun endpointOf(obj: JsonObject): JsonObject? {
            val command = childObject(obj, "clickCommand")
                ?: childObject(obj, "navigationEndpoint")
                ?: childObject(obj, "onTap")
            return command?.let { childObject(it, "browseEndpoint") } ?: childObject(obj, "browseEndpoint")
        }
        fun walk(element: JsonElement) {
            if (moods.size >= 48) return
            when {
                element.isJsonObject -> {
                    val obj = element.asJsonObject
                    val button = childObject(obj, "musicNavigationButtonRenderer")
                        ?: childObject(obj, "chipCloudChipRenderer")
                    if (button != null) {
                        val endpoint = endpointOf(button)
                        val title = textOf(button.get("buttonText"))
                            ?: textOf(button.get("text"))
                            ?: textOf(button.get("title"))
                            .orEmpty()
                        add(title, endpoint?.get("browseId")?.asString.orEmpty(), endpoint?.get("params")?.asString.orEmpty())
                    } else {
                        for ((key, child) in obj.entrySet()) {
                            if (child.isJsonPrimitive || noise(key)) continue
                            walk(child)
                            if (moods.size >= 48) return
                        }
                    }
                }
                element.isJsonArray -> {
                    for (child in element.asJsonArray) {
                        walk(child)
                        if (moods.size >= 48) return
                    }
                }
            }
        }
        walk(root)
        return moods
    }

    private fun browseOf(obj: JsonObject): Pair<String, String> {
        val browse = childObject(obj, "navigationEndpoint")?.let { childObject(it, "browseEndpoint") }
            ?: childObject(obj, "browseEndpoint")
            ?: return "" to ""
        return browse.get("browseId")?.asString.orEmpty() to browse.get("params")?.asString.orEmpty()
    }

    private fun artOf(obj: JsonObject): String {
        val found = ArrayList<Pair<Int, String>>()
        for (name in listOf("thumbnailRenderer", "thumbnail", "thumbnails")) {
            val node = obj.get(name) ?: continue
            collectThumbs(node, found, 0)
        }
        val best = found.map { it.first to artUrl(it.second) }
            .filter { it.second.startsWith("https://") }
            .maxByOrNull { it.first }
            ?.second
        if (!best.isNullOrBlank()) return best
        val video = videoId(obj)
        return if (video != null) "https://i.ytimg.com/vi/$video/hqdefault.jpg" else ""
    }

    private fun artUrl(raw: String): String {
        val url = raw.trim().let { if (it.startsWith("//")) "https:$it" else it }
        return url.replace(wideArt, "=w544-h544").replace(smallArt, "=s544")
    }

    private fun collectThumbs(element: JsonElement, out: ArrayList<Pair<Int, String>>, depth: Int) {
        if (depth > 8) return
        when {
            element.isJsonObject -> {
                val obj = element.asJsonObject
                val url = obj.get("url")?.takeIf { it.isJsonPrimitive }?.asString
                if (!url.isNullOrBlank()) out.add(thumbWidth(obj) to url)
                for ((_, child) in obj.entrySet()) {
                    if (!child.isJsonPrimitive) collectThumbs(child, out, depth + 1)
                }
            }
            element.isJsonArray -> {
                for (child in element.asJsonArray) collectThumbs(child, out, depth + 1)
            }
        }
    }

    private fun thumbWidth(obj: JsonObject): Int {
        val value = obj.get("width") ?: return 0
        if (!value.isJsonPrimitive) return 0
        val primitive = value.asJsonPrimitive
        return when {
            primitive.isNumber -> primitive.asInt
            primitive.isString -> primitive.asString.toIntOrNull() ?: 0
            else -> 0
        }
    }

    private fun shelfTitle(shelf: JsonObject, carousel: Boolean): String {
        if (carousel) {
            val header = childObject(shelf, "header")
            val basic = header?.let { childObject(it, "musicCarouselShelfBasicHeaderRenderer") }
            val titled = textOf(basic?.get("title"))
            if (!titled.isNullOrBlank()) return titled
        }
        return textOf(shelf.get("title")).orEmpty()
    }

    private fun walk(element: JsonElement, rows: ArrayList<MediaRow>, seen: HashSet<String>, songs: IntArray, songCap: Int) {
        if (songs[0] >= songCap || songs[0] >= 80) return
        when {
            element.isJsonObject -> {
                val obj = element.asJsonObject
                val item = childObject(obj, "musicResponsiveListItemRenderer")
                    ?: childObject(obj, "musicTwoRowItemRenderer")
                if (item != null) {
                    val before = rows.size
                    addSong(item, rows, seen)
                    if (rows.size > before) songs[0]++
                    return
                }
                for ((key, child) in obj.entrySet()) {
                    if (child.isJsonPrimitive || noise(key)) continue
                    walk(child, rows, seen, songs, songCap)
                    if (songs[0] >= songCap || songs[0] >= 80) return
                }
            }
            element.isJsonArray -> {
                for (child in element.asJsonArray) {
                    walk(child, rows, seen, songs, songCap)
                    if (songs[0] >= songCap || songs[0] >= 80) return
                }
            }
        }
    }

    private fun addSong(item: JsonObject, rows: ArrayList<MediaRow>, seen: HashSet<String>) {
        val id = videoId(item) ?: return
        if (!seen.add(id)) return
        val title = titleOf(item) ?: return
        if (title.length < 2) return
        rows.add(MediaRow(id, title, artistOf(item), "ytm"))
    }

    private fun childObject(obj: JsonObject, name: String): JsonObject? {
        val child = obj.get(name) ?: return null
        return if (child.isJsonObject) child.asJsonObject else null
    }

    private fun videoId(obj: JsonObject): String? {
        val listed = childObject(obj, "playlistItemData")?.get("videoId")?.asString
        if (listed != null && listed.length == 11) return listed
        val direct = childObject(obj, "watchEndpoint")?.get("videoId")?.asString
        if (direct != null && direct.length == 11) return direct
        val nested = childObject(obj, "navigationEndpoint")
            ?.let { childObject(it, "watchEndpoint") }
            ?.get("videoId")?.asString
        return nested?.takeIf { it.length == 11 }
    }

    private fun titleOf(obj: JsonObject): String? {
        val columns = obj.getAsJsonArray("flexColumns")
        if (columns != null && columns.size() > 0) return columnText(columns[0])
        return textOf(obj.get("title"))
    }

    private fun artistOf(obj: JsonObject): String {
        val columns = obj.getAsJsonArray("flexColumns")
        if (columns != null && columns.size() > 1) {
            return columnText(columns[1]).orEmpty()
        }
        return textOf(obj.get("subtitle")).orEmpty()
    }

    private fun columnText(element: JsonElement?): String? {
        val column = element?.asJsonObject?.getAsJsonObject("musicResponsiveListItemFlexColumnRenderer")
        return textOf(column?.get("text"))
    }

    private fun textOf(element: JsonElement?): String? {
        if (element == null || element.isJsonNull) return null
        if (element.isJsonPrimitive) return element.asString.takeIf { it.isNotBlank() }
        if (!element.isJsonObject) return null
        val simple = element.asJsonObject.get("simpleText")?.asString
        if (!simple.isNullOrBlank()) return simple
        val runs = element.asJsonObject.getAsJsonArray("runs") ?: return null
        val text = buildString {
            for (run in runs) {
                val piece = run.asJsonObject.get("text")?.asString ?: continue
                append(piece)
            }
        }
        return text.takeIf { it.isNotBlank() }
    }

    private fun walk(element: JsonElement, visit: (JsonObject) -> Unit) {
        when {
            element.isJsonObject -> {
                val obj = element.asJsonObject
                visit(obj)
                for ((_, child) in obj.entrySet()) walk(child, visit)
            }
            element.isJsonArray -> {
                for (child in element.asJsonArray) walk(child, visit)
            }
        }
    }

    private data class Client(val id: String, val version: String, val agent: String, val fields: String)

    private fun json(value: String): String = buildString {
        append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                else -> append(ch)
            }
        }
        append('"')
    }
}
