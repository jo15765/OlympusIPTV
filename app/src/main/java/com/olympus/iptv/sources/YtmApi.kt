package com.olympus.iptv.sources

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

object YtmApi {
    private const val VERSION = "1.20251201.01.00"
    private const val AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"
    private const val HOLD_MS = 90_000L
    private val pages = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<MediaRow>>>()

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

    private fun page(key: String, fetch: () -> List<MediaRow>): List<MediaRow> {
        val now = System.currentTimeMillis()
        val hit = pages[key]
        if (hit != null && now - hit.first < HOLD_MS) return hit.second
        val rows = fetch()
        if (pages.size > 12) pages.clear()
        pages[key] = System.currentTimeMillis() to rows
        return rows
    }

    fun audio(videoId: String): String {
        if (videoId.length != 11) throw SourceException("That song has no stream")
        val clients = listOf(
            Client("3", "20.10.35", "com.google.android.youtube/20.10.35 (Linux; U; Android 14; en_US) gzip",
                """"clientName":"ANDROID","clientVersion":"20.10.35","osName":"Android","osVersion":"14","platform":"MOBILE","androidSdkVersion":34"""),
            Client("101", "1.02", "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
                """"clientName":"VISIONOS","clientVersion":"1.02","deviceMake":"Apple","deviceModel":"RealityDevice17,1","osName":"visionOS","osVersion":"26.5.23O471","platform":"MOBILE"""")
        )
        var last = "YouTube Music did not return audio for that song"
        for (client in clients) {
            val found = runCatching { stream(videoId, client) }.getOrElse {
                last = it.message ?: last
                null
            }
            if (!found.isNullOrBlank()) return found
        }
        throw SourceException(last)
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
                if (rate > bestRate) {
                    bestRate = rate
                    bestUrl = url
                }
            }
        }
        return bestUrl
    }

    private fun songs(root: JsonElement): List<MediaRow> {
        val rows = ArrayList<MediaRow>(80)
        walk(root, rows, HashSet(), 80)
        return rows
    }

    /** Home, New, and Radio are shelves: a title, then the songs under it. */
    private fun shelves(root: JsonElement): List<MediaRow> {
        val rows = ArrayList<MediaRow>(80)
        val seen = HashSet<String>()
        collectShelves(root, rows, seen)
        if (rows.none { it.kind == "ytm" }) return songs(root)
        return rows
    }

    private fun collectShelves(element: JsonElement, rows: ArrayList<MediaRow>, seen: HashSet<String>) {
        if (songCount(rows) >= 80) return
        when {
            element.isJsonObject -> {
                val obj = element.asJsonObject
                val carousel = childObject(obj, "musicCarouselShelfRenderer")
                val list = if (carousel == null) childObject(obj, "musicShelfRenderer") else null
                val shelf = carousel ?: list
                if (shelf != null) {
                    addShelf(shelf, carousel != null, rows, seen)
                    return
                }
                for ((key, child) in obj.entrySet()) {
                    if (child.isJsonPrimitive || key == "responseContext" || key == "thumbnail" || key == "thumbnails") continue
                    collectShelves(child, rows, seen)
                    if (songCount(rows) >= 80) return
                }
            }
            element.isJsonArray -> {
                for (child in element.asJsonArray) {
                    collectShelves(child, rows, seen)
                    if (songCount(rows) >= 80) return
                }
            }
        }
    }

    private fun addShelf(shelf: JsonObject, carousel: Boolean, rows: ArrayList<MediaRow>, seen: HashSet<String>) {
        val title = shelfTitle(shelf, carousel)
        val headerAt = rows.size
        if (title.isNotBlank()) rows.add(MediaRow("section:$title", title, "", "section"))
        val before = songCount(rows)
        val contents = shelf.get("contents") ?: shelf
        walk(contents, rows, seen, before + 16)
        if (songCount(rows) == before && headerAt < rows.size) rows.removeAt(headerAt)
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

    private fun songCount(rows: List<MediaRow>): Int = rows.count { it.kind == "ytm" }

    private fun walk(element: JsonElement, rows: ArrayList<MediaRow>, seen: HashSet<String>, songCap: Int) {
        if (songCount(rows) >= songCap || songCount(rows) >= 80) return
        when {
            element.isJsonObject -> {
                val obj = element.asJsonObject
                val item = childObject(obj, "musicResponsiveListItemRenderer")
                    ?: childObject(obj, "musicTwoRowItemRenderer")
                if (item != null) {
                    addSong(item, rows, seen)
                    return
                }
                for ((key, child) in obj.entrySet()) {
                    if (child.isJsonPrimitive || key == "responseContext" || key == "thumbnail" || key == "thumbnails") continue
                    walk(child, rows, seen, songCap)
                    if (songCount(rows) >= songCap || songCount(rows) >= 80) return
                }
            }
            element.isJsonArray -> {
                for (child in element.asJsonArray) {
                    walk(child, rows, seen, songCap)
                    if (songCount(rows) >= songCap || songCount(rows) >= 80) return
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
