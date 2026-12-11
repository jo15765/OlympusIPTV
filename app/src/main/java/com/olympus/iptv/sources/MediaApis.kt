package com.olympus.iptv.sources

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.security.MessageDigest
import java.util.UUID

data class MediaRow(
    val id: String,
    val title: String,
    val detail: String,
    val kind: String,
    val playUrl: String = ""
)

object JellyfinApi {
    fun signIn(address: String, username: String, password: String, deviceId: String): JellyfinLink {
        val url = sourceUrl(address)
        if (url.isBlank() || username.isBlank() || password.isBlank()) {
            throw SourceException("Address, username, and password are required")
        }
        val body = """{"Username":${json(username)},"Pw":${json(password)}}"""
        val text = Net.post("$url/Users/AuthenticateByName", body, mapOf(
            "Accept" to "application/json",
            "Content-Type" to "application/json",
            "X-Emby-Authorization" to authHeader(deviceId)
        ))
        val json = JsonParser.parseString(text).asJsonObject
        val token = json.get("AccessToken")?.asString.orEmpty()
        val user = json.getAsJsonObject("User")
        val userId = user?.get("Id")?.asString.orEmpty()
        val name = user?.get("Name")?.asString ?: username
        if (token.isBlank() || userId.isBlank()) throw SourceException("Jellyfin did not return a sign-in")
        return JellyfinLink(name, url, username, userId, token, deviceId)
    }

    fun views(link: JellyfinLink): List<MediaRow> {
        val text = Net.get("${link.url}/Users/${link.userId}/Views", headers(link))
        return items(text, "Items").map { row ->
            val type = row.kind
            MediaRow(row.id, row.title, if (type == "music") "Music" else "Library", type)
        }
    }

    fun children(link: JellyfinLink, parentId: String): List<MediaRow> {
        val text = Net.get(
            "${link.url}/Users/${link.userId}/Items?ParentId=${enc(parentId)}&Limit=60&SortBy=SortName&Fields=MediaSources",
            headers(link)
        )
        return items(text, "Items")
    }

    fun episodes(link: JellyfinLink, seriesId: String): List<MediaRow> {
        val text = Net.get(
            "${link.url}/Shows/${enc(seriesId)}/Episodes?UserId=${enc(link.userId)}&Limit=80",
            headers(link)
        )
        return items(text, "Items")
    }

    fun playUrl(link: JellyfinLink, itemId: String, audio: Boolean): String {
        val path = if (audio) "Audio" else "Videos"
        return "${link.url}/$path/${enc(itemId)}/stream?static=true&api_key=${enc(link.token)}"
    }

    private fun items(text: String, array: String): List<MediaRow> {
        val root = JsonParser.parseString(text).asJsonObject
        val list = root.getAsJsonArray(array) ?: return emptyList()
        val rows = ArrayList<MediaRow>(list.size())
        for (element in list) {
            val item = element.asJsonObject
            val id = item.get("Id")?.asString ?: continue
            val name = item.get("Name")?.asString ?: continue
            val type = item.get("Type")?.asString ?: "Folder"
            val collection = item.get("CollectionType")?.asString
            val kind = when {
                collection == "music" || type == "MusicAlbum" || type == "Audio" -> "music"
                type == "Series" -> "series"
                type == "Episode" || type == "Movie" || type == "Video" -> "video"
                else -> "folder"
            }
            val year = item.get("ProductionYear")?.takeIf { !it.isJsonNull }?.asString
            val index = item.get("IndexNumber")?.takeIf { !it.isJsonNull }?.asString
            val detail = listOfNotNull(
                if (kind == "video" && !index.isNullOrBlank()) "E$index" else null,
                year
            ).joinToString("  ·  ").ifBlank { type }
            rows.add(MediaRow(id, name, detail, kind))
        }
        return rows
    }

    private fun headers(link: JellyfinLink) = mapOf(
        "Accept" to "application/json",
        "X-Emby-Token" to link.token,
        "X-Emby-Authorization" to authHeader(link.deviceId)
    )

    internal fun authHeader(deviceId: String): String =
        "MediaBrowser Client=\"Olympus IPTV\", Device=\"Android TV\", DeviceId=\"$deviceId\", Version=\"1\""
}

object EmbyConnect {
    fun signIn(email: String, password: String, deviceId: String): List<JellyfinLink> {
        if (email.isBlank() || password.isBlank()) {
            throw SourceException("Email and password are required")
        }
        val app = mapOf(
            "Accept" to "application/json",
            "X-Application" to "Olympus IPTV/1.0"
        )
        val auth = Net.post(
            "https://connect.emby.media/service/user/authenticate",
            """{"nameOrEmail":${json(email)},"rawpw":${json(password)}}""",
            app
        )
        val root = JsonParser.parseString(auth).asJsonObject
        val connectToken = root.get("AccessToken")?.asString.orEmpty()
        val userId = root.getAsJsonObject("User")?.get("Id")?.asString.orEmpty()
        if (connectToken.isBlank() || userId.isBlank()) {
            throw SourceException("Emby Connect did not return a sign-in")
        }
        val listed = Net.get(
            "https://connect.emby.media/service/servers?userId=${enc(userId)}",
            app + ("X-Connect-UserToken" to connectToken)
        )
        val parsed = JsonParser.parseString(listed)
        val servers = when {
            parsed.isJsonArray -> parsed.asJsonArray
            parsed.isJsonObject -> parsed.asJsonObject.getAsJsonArray("Items")
            else -> null
        } ?: throw SourceException("Emby Connect did not list a server")
        val jobs = ArrayList<java.util.concurrent.CompletableFuture<JellyfinLink?>>(servers.size())
        for (element in servers) {
            val server = element.asJsonObject
            val name = server.get("Name")?.asString ?: "Emby"
            val url = sourceUrl(
                server.get("Url")?.asString ?: server.get("LocalAddress")?.asString.orEmpty()
            )
            val accessKey = server.get("AccessKey")?.asString.orEmpty()
            if (url.isBlank()) continue
            jobs.add(java.util.concurrent.CompletableFuture.supplyAsync {
                val exchanged = runCatching { exchange(url, userId, accessKey, deviceId) }.getOrNull() ?: return@supplyAsync null
                JellyfinLink(name, url, email, exchanged.first, exchanged.second, deviceId)
            })
        }
        val links = ArrayList<JellyfinLink>(jobs.size)
        for (job in jobs) job.get()?.let { links.add(it) }
        if (links.isEmpty()) throw SourceException("Emby Connect signed in, but no server accepted it")
        return links
    }

    private fun exchange(url: String, connectUserId: String, accessKey: String, deviceId: String): Pair<String, String> {
        val headers = buildMap {
            put("Accept", "application/json")
            put("X-Emby-Authorization", JellyfinApi.authHeader(deviceId))
            if (accessKey.isNotBlank()) put("X-Emby-Token", accessKey)
        }
        val text = Net.post(
            "$url/Connect/Exchange?format=json",
            """{"ConnectUserId":${json(connectUserId)}}""",
            headers
        )
        val json = JsonParser.parseString(text).asJsonObject
        val user = json.get("LocalUserId")?.asString.orEmpty()
        val token = json.get("AccessToken")?.asString.orEmpty()
        if (user.isBlank() || token.isBlank()) throw SourceException("Emby did not finish the sign-in")
        return user to token
    }

    private fun enc(value: String): String = java.net.URLEncoder.encode(value, Charsets.UTF_8.name())
}

object PlexApi {
    fun createPin(clientId: String): Pair<String, String> {
        val text = Net.post("https://plex.tv/api/v2/pins?strong=true", "{}", headers(clientId, null))
        val json = JsonParser.parseString(text).asJsonObject
        val id = json.get("id").text()
        val code = json.get("code").text()
        if (id.isNullOrBlank() || code.isNullOrBlank()) throw SourceException("Plex did not return a code")
        return id.trim('"') to code
    }

    fun poll(clientId: String, pinId: String): String? {
        val text = Net.get("https://plex.tv/api/v2/pins/$pinId", headers(clientId, null))
        val token = JsonParser.parseString(text).asJsonObject.get("authToken")?.asString
        return token?.takeIf { it.isNotBlank() }
    }

    fun linkServer(clientId: String, accountToken: String): PlexLink {
        val text = Net.get(
            "https://plex.tv/api/v2/resources?includeHttps=1&includeRelay=1",
            headers(clientId, accountToken)
        )
        val list = JsonParser.parseString(text).asJsonArray
        var best: PlexLink? = null
        var bestRank = Int.MAX_VALUE
        for (element in list) {
            val server = element.asJsonObject
            val provides = server.get("provides")?.asString.orEmpty()
            if (!provides.split(',').contains("server")) continue
            val token = server.get("accessToken")?.asString ?: continue
            val name = server.get("name")?.asString ?: "Plex"
            val connections = server.getAsJsonArray("connections") ?: continue
            for (connection in connections) {
                val row = connection.asJsonObject
                val uri = row.get("uri")?.asString ?: continue
                if (!uri.startsWith("http")) continue
                val rank = (if (row.flag("relay")) 10 else 0) +
                    (if (row.flag("local")) 0 else 2) +
                    (if (uri.startsWith("https")) 0 else 1)
                if (rank < bestRank) {
                    bestRank = rank
                    best = PlexLink(clientId, token, name, sourceUrl(uri))
                }
            }
        }
        return best ?: throw SourceException("No Plex server was found for that account")
    }

    fun sections(link: PlexLink): List<MediaRow> {
        val text = Net.get("${link.serverUrl}/library/sections", plexHeaders(link))
        val dirs = JsonParser.parseString(text).asJsonObject
            .getAsJsonObject("MediaContainer")
            ?.getAsJsonArray("Directory")
            ?: return emptyList()
        return dirs.mapNotNull { element ->
            val dir = element.asJsonObject
            val key = dir.get("key")?.asString ?: return@mapNotNull null
            val title = dir.get("title")?.asString ?: return@mapNotNull null
            val type = dir.get("type")?.asString ?: "show"
            MediaRow(key, title, type.replaceFirstChar { it.uppercase() }, "folder")
        }
    }

    fun sectionItems(link: PlexLink, sectionKey: String): List<MediaRow> {
        val text = Net.get("${link.serverUrl}/library/sections/${enc(sectionKey)}/all", plexHeaders(link))
        return metadata(text)
    }

    fun children(link: PlexLink, ratingKey: String): List<MediaRow> {
        val text = Net.get("${link.serverUrl}/library/metadata/${enc(ratingKey)}/children", plexHeaders(link))
        return metadata(text)
    }

    fun playUrl(link: PlexLink, ratingKey: String): String {
        val text = Net.get("${link.serverUrl}/library/metadata/${enc(ratingKey)}", plexHeaders(link))
        val part = metadataObject(text)?.getAsJsonArray("Media")
            ?.firstOrNull()?.asJsonObject
            ?.getAsJsonArray("Part")
            ?.firstOrNull()?.asJsonObject
            ?.get("key")?.asString
            ?: throw SourceException("That title has no file to play")
        val path = if (part.startsWith("http")) part else link.serverUrl + part
        val join = if (path.contains("?")) "&" else "?"
        return "$path${join}X-Plex-Token=${enc(link.token)}"
    }

    private fun metadata(text: String): List<MediaRow> {
        val list = JsonParser.parseString(text).asJsonObject
            .getAsJsonObject("MediaContainer")
            ?.getAsJsonArray("Metadata")
            ?: return emptyList()
        return list.mapNotNull { element ->
            val item = element.asJsonObject
            val key = item.get("ratingKey")?.asString ?: return@mapNotNull null
            val title = item.get("title")?.asString ?: return@mapNotNull null
            val type = item.get("type")?.asString ?: "movie"
            val year = item.get("year")?.takeIf { !it.isJsonNull }?.asString
            val kind = if (type == "artist" || type == "album" || type == "track") "music" else if (type == "show" || type == "season") "folder" else "video"
            MediaRow(key, title, year ?: type, kind)
        }
    }

    private fun metadataObject(text: String): JsonObject? =
        JsonParser.parseString(text).asJsonObject
            .getAsJsonObject("MediaContainer")
            ?.getAsJsonArray("Metadata")
            ?.firstOrNull()?.asJsonObject

    private fun headers(clientId: String, token: String?): Map<String, String> {
        val map = linkedMapOf(
            "Accept" to "application/json",
            "X-Plex-Product" to "Olympus IPTV",
            "X-Plex-Version" to "1.0",
            "X-Plex-Client-Identifier" to clientId,
            "X-Plex-Device" to "Android TV"
        )
        if (!token.isNullOrBlank()) map["X-Plex-Token"] = token
        return map
    }

    private fun plexHeaders(link: PlexLink) = headers(link.clientId, link.token)

    fun newClientId(): String = UUID.randomUUID().toString()
}

object JellyseerrApi {
    fun check(address: String, apiKey: String): JellyseerrLink {
        val url = sourceUrl(address)
        if (url.isBlank() || apiKey.isBlank()) throw SourceException("Address and API key are required")
        val link = JellyseerrLink(url, apiKey.trim())
        val me = runCatching { Net.get("$url/api/v1/auth/me", headers(link)) }
        if (me.isSuccess) return link
        val error = me.exceptionOrNull()
        if (error is SourceException && error.message?.contains("404") == true) {
            Net.get("$url/api/v1/request?take=1", headers(link))
            return link
        }
        throw error ?: SourceException("Jellyseerr did not answer")
    }

    fun search(link: JellyseerrLink, query: String): List<MediaRow> {
        val text = Net.get("$link.url/api/v1/search?page=1&query=${enc(query)}", headers(link))
        val results = JsonParser.parseString(text).asJsonObject.getAsJsonArray("results") ?: return emptyList()
        val rows = ArrayList<MediaRow>()
        for (element in results) {
            val item = element.asJsonObject
            val type = item.get("mediaType")?.asString ?: continue
            if (type != "movie" && type != "tv") continue
            val id = item.get("id").text() ?: continue
            val title = if (type == "tv") item.get("name")?.asString else item.get("title")?.asString
            if (title.isNullOrBlank()) continue
            val date = if (type == "tv") item.get("firstAirDate")?.asString else item.get("releaseDate")?.asString
            val year = date?.take(4).orEmpty()
            rows.add(MediaRow(id, title, listOf(type, year).filter { it.isNotBlank() }.joinToString("  ·  "), type))
        }
        return rows
    }

    fun request(link: JellyseerrLink, row: MediaRow) {
        val seasons = if (row.kind == "tv") ""","seasons":"all"""" else ""
        val body = """{"mediaType":${json(row.kind)},"mediaId":${row.id}$seasons}"""
        Net.post("${link.url}/api/v1/request", body, headers(link))
    }

    private fun headers(link: JellyseerrLink) = mapOf(
        "Accept" to "application/json",
        "X-Api-Key" to link.apiKey
    )
}

object MusicApi {
    fun ping(link: MusicLink) {
        val url = sourceUrl(link.url)
        if (url.isBlank() || link.username.isBlank() || link.password.isBlank()) {
            throw SourceException("Address, username, and password are required")
        }
        val text = Net.get(open(link, "ping.view"))
        val status = JsonParser.parseString(text).asJsonObject
            .getAsJsonObject("subsonic-response")
            ?.get("status")?.asString
        if (status != "ok") throw SourceException("The music server rejected that sign-in")
    }

    fun albums(link: MusicLink): List<MediaRow> {
        val text = Net.get(open(link, "getAlbumList2.view", "type" to "newest", "size" to "40"))
        val list = JsonParser.parseString(text).asJsonObject
            .getAsJsonObject("subsonic-response")
            ?.getAsJsonObject("albumList2")
            ?.getAsJsonArray("album")
            ?: return emptyList()
        return list.mapNotNull { element ->
            val album = element.asJsonObject
            val id = album.get("id")?.asString ?: return@mapNotNull null
            val name = album.get("name")?.asString ?: album.get("title")?.asString ?: return@mapNotNull null
            val artist = album.get("artist")?.asString.orEmpty()
            MediaRow(id, name, artist, "album")
        }
    }

    fun tracks(link: MusicLink, albumId: String): List<MediaRow> {
        val text = Net.get(open(link, "getAlbum.view", "id" to albumId))
        val list = JsonParser.parseString(text).asJsonObject
            .getAsJsonObject("subsonic-response")
            ?.getAsJsonObject("album")
            ?.getAsJsonArray("song")
            ?: return emptyList()
        return list.mapNotNull { element ->
            val song = element.asJsonObject
            val id = song.get("id")?.asString ?: return@mapNotNull null
            val title = song.get("title")?.asString ?: return@mapNotNull null
            val artist = song.get("artist")?.asString.orEmpty()
            MediaRow(id, title, artist, "track", stream(link, id))
        }
    }

    private fun stream(link: MusicLink, id: String): String = open(link, "stream.view", "id" to id)

    private fun open(link: MusicLink, view: String, vararg extra: Pair<String, String>): String {
        val salt = UUID.randomUUID().toString().replace("-", "").take(8)
        val token = md5(link.password + salt)
        val query = buildString {
            append(sourceUrl(link.url))
            append("/rest/")
            append(view)
            append("?u=").append(enc(link.username))
            append("&t=").append(token)
            append("&s=").append(salt)
            append("&v=1.16.1&c=Olympus&f=json")
            for ((key, value) in extra) append("&").append(key).append("=").append(enc(value))
        }
        return query
    }

    private fun md5(value: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(value.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }
}

object SportsApi {
    private const val HOLD_MS = 45_000L
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<MediaRow>>>()
    private val inflight = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<List<MediaRow>>>()

    fun scoreboard(sport: String, league: String): List<MediaRow> = load("$sport/$league") {
        val text = Net.get("https://site.api.espn.com/apis/site/v2/sports/$sport/$league/scoreboard")
        parse(text)
    }

    /** Every league at once. A second open of All reuses the board for 45 seconds. */
    fun boards(leagues: List<Triple<String, String, String>>): List<MediaRow> = load("all") {
        val parts = leagues.map { (sport, league, label) ->
            java.util.concurrent.CompletableFuture.supplyAsync {
                val games = runCatching { scoreboard(sport, league) }.getOrDefault(emptyList())
                if (label.isEmpty() || games.isEmpty()) games
                else games.map { game -> game.copy(title = "$label   ${game.title}") }
            }
        }
        val rows = ArrayList<MediaRow>()
        for (part in parts) rows.addAll(part.get())
        rows
    }

    private fun load(key: String, fetch: () -> List<MediaRow>): List<MediaRow> {
        val now = System.currentTimeMillis()
        val hit = cache[key]
        if (hit != null && now - hit.first < HOLD_MS) return hit.second
        val created = java.util.concurrent.CompletableFuture<List<MediaRow>>()
        val existing = inflight.putIfAbsent(key, created)
        if (existing != null) return existing.get()
        return try {
            val rows = fetch()
            cache[key] = System.currentTimeMillis() to rows
            created.complete(rows)
            rows
        } catch (error: Throwable) {
            created.completeExceptionally(error)
            throw error
        } finally {
            inflight.remove(key, created)
        }
    }

    private fun parse(text: String): List<MediaRow> {
        val events = JsonParser.parseString(text).asJsonObject.getAsJsonArray("events") ?: return emptyList()
        val rows = ArrayList<MediaRow>(events.size())
        for (element in events) {
            val event = element.asJsonObject
            val id = event.get("id")?.asString ?: continue
            val competition = event.getAsJsonArray("competitions")?.firstOrNull()?.asJsonObject
            val teams = competition?.getAsJsonArray("competitors")
            var home = ""
            var away = ""
            var homeScore = ""
            var awayScore = ""
            if (teams != null) {
                for (teamElement in teams) {
                    val team = teamElement.asJsonObject
                    val club = team.getAsJsonObject("team")
                    val name = club?.get("shortDisplayName")?.asString
                        ?: club?.get("displayName")?.asString
                        ?: continue
                    val score = team.get("score")?.asString.orEmpty()
                    if (team.get("homeAway")?.asString == "home") {
                        home = name
                        homeScore = score
                    } else {
                        away = name
                        awayScore = score
                    }
                }
            }
            val status = competition?.getAsJsonObject("status")?.getAsJsonObject("type")
            val detail = status?.get("shortDetail")?.asString
                ?: event.get("status")?.asJsonObject?.getAsJsonObject("type")?.get("shortDetail")?.asString
                ?: ""
            val state = status?.get("state")?.asString ?: ""
            val title = when {
                home.isBlank() -> event.get("shortName")?.asString ?: event.get("name")?.asString ?: "Game"
                awayScore.isNotBlank() || homeScore.isNotBlank() -> "$away  $awayScore  –  $homeScore  $home"
                else -> "$away  at  $home"
            }
            rows.add(MediaRow(id, title, detail, state, "$away|$home"))
        }
        return rows
    }
}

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

private fun enc(value: String): String = java.net.URLEncoder.encode(value, "UTF-8")

private fun JsonObject.flag(name: String): Boolean {
    val value = get(name) ?: return false
    if (value.isJsonNull) return false
    return value.asString == "1" || value.asString == "true"
}

private fun com.google.gson.JsonArray?.firstOrNull(): com.google.gson.JsonElement? =
    if (this == null || size() == 0) null else get(0)

private fun com.google.gson.JsonElement?.text(): String? {
    if (this == null || isJsonNull || !isJsonPrimitive) return null
    val primitive = asJsonPrimitive
    return when {
        primitive.isString -> primitive.asString
        primitive.isNumber -> primitive.asNumber.toString()
        else -> null
    }
}
