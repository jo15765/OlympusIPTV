package com.olympus.iptv.playlist

import com.google.gson.JsonParser
import com.olympus.iptv.BuildConfig
import okhttp3.Request
import java.net.URLEncoder

object MediaDetailMetadata {
    data class CastMember(
        val id: Int,
        val name: String,
        val role: String,
        val photoUrl: String?
    )

    data class EpisodeInfo(
        val episodeNumber: Int,
        val title: String,
        val airDate: String,
        val runtimeMinutes: Int?,
        val overview: String,
        val stillUrl: String?
    )

    data class Score(val source: String, val value: String)

    data class MediaDetail(
        val tmdbId: Int,
        val isTv: Boolean,
        val title: String,
        val logoUrl: String?,
        val backdropUrl: String?,
        val posterUrl: String?,
        val rating: String?,
        val years: String?,
        val network: String?,
        val seasonCount: Int?,
        val contentRating: String?,
        val genres: List<String>,
        val overview: String,
        val trailerKey: String?,
        val cast: List<CastMember>,
        val scores: List<Score> = emptyList(),
        val trailerUrl: String? = null
    )

    private const val IMG_BACKDROP = "https://image.tmdb.org/t/p/w1280"
    private const val IMG_POSTER = "https://image.tmdb.org/t/p/w500"
    private const val IMG_LOGO = "https://image.tmdb.org/t/p/w500"
    private const val IMG_STILL = "https://image.tmdb.org/t/p/w500"
    private const val IMG_PROFILE = "https://image.tmdb.org/t/p/w300"
    private val detailCache = java.util.concurrent.ConcurrentHashMap<String, MediaDetail>()
    private val seasonCache = java.util.concurrent.ConcurrentHashMap<String, Map<Int, EpisodeInfo>>()

    fun loadDetail(rawTitle: String, isTv: Boolean, knownTmdbId: Int = 0): MediaDetail? {
        val cleanedKey = com.olympus.iptv.data.Titles.clean(rawTitle).ifBlank { rawTitle.trim() }
            .lowercase(java.util.Locale.US)
        val cacheKey = "${if (isTv) "tv" else "movie"}:$cleanedKey"
        detailCache[cacheKey]?.let { return it }
        val loaded = loadDetailUncached(rawTitle, isTv, knownTmdbId) ?: return null
        if (detailCache.size >= 48) detailCache.clear()
        detailCache[cacheKey] = loaded
        return loaded
    }

    private fun loadDetailUncached(rawTitle: String, isTv: Boolean, knownTmdbId: Int = 0): MediaDetail? = runCatching {
        val key = BuildConfig.TMDB_API_KEY.trim()
        val cleaned = com.olympus.iptv.data.Titles.clean(rawTitle).ifBlank { rawTitle.trim() }
        val watch = watchmode(cleaned, isTv)
        val listed = omdbScores(watch?.imdbId, cleaned, isTv)
        val type = if (isTv) "tv" else "movie"
        val id = when {
            key.isBlank() -> 0
            knownTmdbId > 0 -> knownTmdbId
            else -> searchTmdbId(key, cleaned, type) ?: 0
        }
        if (id <= 0) return@runCatching fromWatch(watch, cleaned, isTv, listed)

        val append = if (isTv) "credits,videos,images,content_ratings" else "credits,videos,images,release_dates"
        val url = "https://api.themoviedb.org/3/$type/$id?api_key=$key&append_to_response=$append&include_image_language=en,null"
        val body = getJson(url) ?: return@runCatching fromWatch(watch, cleaned, isTv, listed)
        val root = JsonParser.parseString(body).asJsonObject

        val title = (if (isTv) root.str("name") else root.str("title")).ifBlank { cleaned }
        val backdrop = root.str("backdrop_path").takeIf { it.isNotBlank() }?.let { "$IMG_BACKDROP$it" }
        val poster = root.str("poster_path").takeIf { it.isNotBlank() }?.let { "$IMG_POSTER$it" }
        val vote = root.get("vote_average")?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0
        val rating = if (vote > 0.1) String.format("%.1f", vote) else null
        val scores = scoreLine(vote, watch, listed)

        val years = if (isTv) {
            val first = root.str("first_air_date").take(4)
            val last = root.str("last_air_date").take(4)
            when {
                first.isNotBlank() && last.isNotBlank() && first != last -> "$first – $last"
                first.isNotBlank() -> first
                else -> null
            }
        } else {
            root.str("release_date").take(4).takeIf { it.isNotBlank() }
        }

        val network = if (isTv) {
            root.array("networks")?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject?.str("name")?.takeIf { it.isNotBlank() }
        } else {
            root.array("production_companies")?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject?.str("name")?.takeIf { it.isNotBlank() }
        }

        val seasons = if (isTv) root.get("number_of_seasons")?.takeIf { !it.isJsonNull }?.asInt else null
        val genres = ArrayList<String>()
        root.array("genres")?.forEach { el ->
            if (!el.isJsonObject) return@forEach
            val g = el.asJsonObject.str("name")
            if (g.isNotBlank()) genres.add(g)
        }

        val contentRating = extractContentRating(root, isTv)
        val logoUrl = extractLogo(root)
        val trailerKey = extractTrailer(root) ?: watch?.youtubeKey
        val cast = extractCast(root)
        val overview = root.str("overview").ifBlank { watch?.plot.orEmpty() }

        MediaDetail(
            tmdbId = id,
            isTv = isTv,
            title = title,
            logoUrl = logoUrl,
            backdropUrl = backdrop,
            posterUrl = poster,
            rating = rating,
            years = years,
            network = network,
            seasonCount = seasons,
            contentRating = contentRating,
            genres = genres,
            overview = overview,
            trailerKey = trailerKey,
            cast = cast,
            scores = scores,
            trailerUrl = watch?.trailerUrl
        )
    }.getOrNull()

    fun loadSeasonEpisodes(tmdbId: Int, seasonNumber: Int): Map<Int, EpisodeInfo> {
        val cacheKey = "$tmdbId:$seasonNumber"
        seasonCache[cacheKey]?.let { return it }
        val loaded = loadSeasonEpisodesUncached(tmdbId, seasonNumber)
        if (loaded.isNotEmpty()) {
            if (seasonCache.size >= 64) seasonCache.clear()
            seasonCache[cacheKey] = loaded
        }
        return loaded
    }

    private fun loadSeasonEpisodesUncached(tmdbId: Int, seasonNumber: Int): Map<Int, EpisodeInfo> {
        val key = BuildConfig.TMDB_API_KEY.trim()
        if (key.isBlank() || tmdbId <= 0) return emptyMap()
        val url = "https://api.themoviedb.org/3/tv/$tmdbId/season/$seasonNumber?api_key=$key"
        val body = getJson(url) ?: return emptyMap()
        val root = JsonParser.parseString(body).asJsonObject
        val out = LinkedHashMap<Int, EpisodeInfo>()
        root.array("episodes")?.forEach { el ->
            if (!el.isJsonObject) return@forEach
            val obj = el.asJsonObject
            val num = obj.get("episode_number")?.asInt ?: return@forEach
            val name = obj.str("name")
            val air = formatAirDate(obj.str("air_date"))
            val runtime = obj.get("runtime")?.takeIf { !it.isJsonNull }?.asInt
            val overview = obj.str("overview")
            val still = obj.str("still_path").takeIf { it.isNotBlank() }?.let { "$IMG_STILL$it" }
            out[num] = EpisodeInfo(num, name, air, runtime, overview, still)
        }
        return out
    }

    private data class WatchHit(
        val plot: String,
        val criticScore: Int,
        val userRating: Double,
        val trailerUrl: String?,
        val youtubeKey: String?,
        val imdbId: String?
    )

    private data class OmdbScores(
        val tomatoes: String?,
        val metacritic: String?,
        val imdb: String?
    )

    private fun fromWatch(watch: WatchHit?, cleaned: String, isTv: Boolean, listed: OmdbScores?): MediaDetail? {
        val scores = scoreLine(0.0, watch, listed)
        if (watch == null && scores.isEmpty()) return null
        if (watch == null) {
            return MediaDetail(
                tmdbId = 0,
                isTv = isTv,
                title = cleaned,
                logoUrl = null,
                backdropUrl = null,
                posterUrl = null,
                rating = null,
                years = null,
                network = null,
                seasonCount = null,
                contentRating = null,
                genres = emptyList(),
                overview = "",
                trailerKey = null,
                cast = emptyList(),
                scores = scores,
                trailerUrl = null
            )
        }
        if (watch.plot.isBlank() && scores.isEmpty() && watch.youtubeKey.isNullOrBlank()) return null
        return MediaDetail(
            tmdbId = 0,
            isTv = isTv,
            title = cleaned,
            logoUrl = null,
            backdropUrl = null,
            posterUrl = null,
            rating = null,
            years = null,
            network = null,
            seasonCount = null,
            contentRating = null,
            genres = emptyList(),
            overview = watch.plot,
            trailerKey = watch.youtubeKey,
            cast = emptyList(),
            scores = scores,
            trailerUrl = watch.trailerUrl
        )
    }

    private fun scoreLine(tmdbVote: Double, watch: WatchHit?, listed: OmdbScores?): List<Score> {
        val scores = ArrayList<Score>(4)
        val tomatoes = listed?.tomatoes?.takeIf { it.isNotBlank() && !it.equals("N/A", true) }
            ?: watch?.criticScore?.takeIf { it > 0 }?.let { "$it%" }
        if (!tomatoes.isNullOrBlank()) scores.add(Score("Rotten Tomatoes", tomatoes))
        val metacritic = listed?.metacritic?.takeIf { it.isNotBlank() && !it.equals("N/A", true) }
        if (!metacritic.isNullOrBlank()) scores.add(Score("Metacritic", metacritic))
        val imdb = listed?.imdb?.takeIf { it.isNotBlank() && !it.equals("N/A", true) }
            ?: watch?.userRating?.takeIf { it > 0.0 }?.let { String.format("%.1f/10", it) }
        if (!imdb.isNullOrBlank()) scores.add(Score("IMDb", imdb))
        if (tmdbVote > 0.1) scores.add(Score("TMDB", String.format("%.1f/10", tmdbVote)))
        return scores
    }

    private fun omdbScores(imdbId: String?, title: String, isTv: Boolean): OmdbScores? {
        val key = BuildConfig.OMDB_API_KEY.trim().ifBlank { "trilogy" }
        val named = queryAttempts(title).firstOrNull()?.let { splitYear(it).first }.orEmpty().ifBlank { title.trim() }
        val url = when {
            !imdbId.isNullOrBlank() ->
                "https://www.omdbapi.com/?apikey=$key&i=" + URLEncoder.encode(imdbId, "UTF-8")
            named.isNotBlank() -> {
                val type = if (isTv) "series" else "movie"
                "https://www.omdbapi.com/?apikey=$key&type=$type&t=" + URLEncoder.encode(named, "UTF-8")
            }
            else -> return null
        }
        val body = getJson(url) ?: return null
        val row = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return null
        if (row.str("Response").equals("False", true)) return null
        var tomatoes: String? = null
        var metacritic: String? = null
        var imdb: String? = null
        row.array("Ratings")?.forEach { el ->
            if (!el.isJsonObject) return@forEach
            val source = el.asJsonObject.str("Source")
            val value = el.asJsonObject.str("Value")
            when {
                source.equals("Rotten Tomatoes", true) -> tomatoes = value
                source.equals("Metacritic", true) -> metacritic = value.substringBefore("/").ifBlank { value }
                source.contains("Internet Movie Database", true) -> imdb = value
            }
        }
        if (metacritic.isNullOrBlank()) {
            val meta = row.str("Metascore")
            if (meta.isNotBlank() && !meta.equals("N/A", true)) metacritic = meta
        }
        if (tomatoes == null && metacritic == null && imdb == null) return null
        return OmdbScores(tomatoes, metacritic, imdb)
    }

    private fun watchmode(title: String, isTv: Boolean): WatchHit? {
        val key = BuildConfig.WATCHMODE_API_KEY.trim()
        val query = queryAttempts(title).firstOrNull()?.let { splitYear(it).first } ?: return null
        if (key.isBlank() || query.isBlank()) return null
        val type = if (isTv) "tv_series" else "movie"
        val search = "https://api.watchmode.com/v1/search/?search_field=name&search_value=" +
            URLEncoder.encode(query, "UTF-8") + "&types=$type"
        val searchBody = getJson(search, key) ?: return null
        val first = runCatching {
            JsonParser.parseString(searchBody).asJsonObject.getAsJsonArray("title_results")
                ?.firstOrNull()?.asJsonObject
        }.getOrNull() ?: return null
        val id = first.get("id")?.takeIf { !it.isJsonNull }?.asInt ?: return null
        val detailsBody = getJson("https://api.watchmode.com/v1/title/$id/details/", key) ?: return null
        val row = runCatching { JsonParser.parseString(detailsBody).asJsonObject }.getOrNull() ?: return null
        val trailer = row.str("trailer").takeIf { it.startsWith("http") }
        val critic = row.get("critic_score")?.takeIf { !it.isJsonNull }?.asInt ?: 0
        val user = row.get("user_rating")?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0
        val imdbId = row.str("imdb_id").takeIf { it.startsWith("tt") }
        return WatchHit(
            plot = row.str("plot_overview"),
            criticScore = critic,
            userRating = user,
            trailerUrl = trailer,
            youtubeKey = trailer?.let { youtubeKey(it) },
            imdbId = imdbId
        )
    }

    private fun youtubeKey(url: String): String? {
        Regex("""[?&]v=([\w-]{6,})""").find(url)?.groupValues?.getOrNull(1)?.let { return it }
        return Regex("""youtu\.be/([\w-]{6,})""").find(url)?.groupValues?.getOrNull(1)
    }

    private fun searchTmdbId(key: String, title: String, type: String): Int? {
        val attempts = queryAttempts(title)
        for (query in attempts) {
            val (bare, year) = splitYear(query)
            if (!year.isNullOrBlank()) {
                searchOnce(key, bare, type, year)?.let { return it }
            }
            searchOnce(key, bare, type, null)?.let { return it }
        }
        return null
    }

    private fun queryAttempts(raw: String): List<String> {
        val base = TitleRatings.cleanTitle(com.olympus.iptv.data.Titles.clean(raw)).ifBlank { raw.trim() }
        val out = LinkedHashSet<String>()
        fun add(value: String) {
            val text = value.replace(Regex("""\s{2,}"""), " ").trim()
            if (text.length >= 2) out.add(text)
        }
        add(base)
        add(base.replace(Regex("""^[A-Za-z]{2,3}\s*[|:]\s*"""), ""))
        if (base.count { it == '.' } >= 2) add(base.replace('.', ' '))
        add(base.replace(Regex("""(?i)\b(season|series)\s*\d{1,2}\b"""), " "))
        return out.take(3)
    }

    private fun splitYear(title: String): Pair<String, String?> {
        val paren = Regex("""\((19|20)\d{2}\)""").find(title)
        if (paren != null) {
            val bare = title.removeRange(paren.range).replace(Regex("""\s{2,}"""), " ").trim()
            return bare.ifBlank { title } to paren.value.filter { it.isDigit() }
        }
        val end = Regex("""\s+((?:19|20)\d{2})$""").find(title)
        if (end != null) {
            return title.removeRange(end.range).trim().ifBlank { title } to end.groupValues[1]
        }
        return title to null
    }

    private fun searchOnce(key: String, title: String, type: String, year: String?): Int? {
        if (title.isBlank()) return null
        val q = URLEncoder.encode(title, "UTF-8")
        val yearParam = when {
            year.isNullOrBlank() -> ""
            type == "tv" -> "&first_air_date_year=$year"
            else -> "&year=$year"
        }
        val url = "https://api.themoviedb.org/3/search/$type?api_key=$key&query=$q$yearParam"
        val body = getJson(url) ?: return null
        val results = runCatching {
            JsonParser.parseString(body).asJsonObject.getAsJsonArray("results")
        }.getOrNull() ?: return null
        val wanted = title.lowercase()
        val ranked = results.mapNotNull { el ->
            val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val id = obj.get("id")?.takeIf { !it.isJsonNull }?.asInt ?: return@mapNotNull null
            val name = (obj.str("title").ifBlank { obj.str("name") }).lowercase()
            id to name
        }
        return ranked.firstOrNull { it.second == wanted }?.first
            ?: ranked.firstOrNull()?.first
    }

    private fun extractLogo(root: com.google.gson.JsonObject): String? {
        val logos = root.child("images")?.array("logos") ?: return null
        val en = logos.firstOrNull { it.isJsonObject && it.asJsonObject.str("iso_639_1") == "en" }?.asJsonObject
            ?: logos.firstOrNull { it.isJsonObject }?.asJsonObject
        val path = en?.str("file_path").orEmpty()
        return if (path.isNotBlank()) "$IMG_LOGO$path" else null
    }

    private fun extractContentRating(root: com.google.gson.JsonObject, isTv: Boolean): String? {
        if (isTv) {
            val arr = root.child("content_ratings")?.array("results") ?: return null
            val us = arr.firstOrNull { it.isJsonObject && it.asJsonObject.str("iso_3166_1") == "US" }?.asJsonObject
                ?: arr.firstOrNull { it.isJsonObject }?.asJsonObject
            return us?.str("rating")?.takeIf { it.isNotBlank() }
        }
        val arr = root.child("release_dates")?.array("results") ?: return null
        val us = arr.firstOrNull { it.isJsonObject && it.asJsonObject.str("iso_3166_1") == "US" }?.asJsonObject ?: return null
        val dates = us.array("release_dates") ?: return null
        return dates.firstOrNull { it.isJsonObject && it.asJsonObject.str("certification").isNotBlank() }
            ?.asJsonObject?.str("certification")
    }

    private fun extractTrailer(root: com.google.gson.JsonObject): String? {
        val vids = root.child("videos")?.array("results") ?: return null
        val yt = vids.firstOrNull {
            it.isJsonObject && it.asJsonObject.str("site").equals("YouTube", true) &&
                it.asJsonObject.str("type").equals("Trailer", true)
        } ?: vids.firstOrNull { it.isJsonObject && it.asJsonObject.str("site").equals("YouTube", true) }
        return yt?.asJsonObject?.str("key")?.takeIf { it.isNotBlank() }
    }

    private fun extractCast(root: com.google.gson.JsonObject): List<CastMember> {
        val arr = root.child("credits")?.array("cast") ?: return emptyList()
        val out = ArrayList<CastMember>(16)
        for (el in arr) {
            if (out.size >= 16) break
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            val id = o.get("id")?.takeIf { !it.isJsonNull }?.asInt ?: continue
            val name = o.str("name")
            if (name.isBlank()) continue
            val role = o.str("character")
            val photo = o.str("profile_path").takeIf { it.isNotBlank() }?.let { "$IMG_PROFILE$it" }
            out.add(CastMember(id, name, role, photo))
        }
        return out
    }

    private fun formatAirDate(iso: String): String {
        if (iso.length < 10) return iso
        val months = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
        val y = iso.substring(0, 4)
        val m = iso.substring(5, 7).toIntOrNull()?.minus(1)?.let { months.getOrNull(it) } ?: return iso
        val d = iso.substring(8, 10).toIntOrNull() ?: return iso
        return "$m $d, $y"
    }

    private fun getJson(url: String, watchmodeKey: String? = null): String? = runCatching {
        val builder = Request.Builder().url(url).get()
        if (!watchmodeKey.isNullOrBlank()) builder.header("X-API-Key", watchmodeKey)
        HttpClients.shared.newCall(builder.build()).execute().use { resp ->
            if (!resp.isSuccessful) null else resp.body.string()
        }
    }.getOrNull()

    private fun com.google.gson.JsonObject.child(key: String): com.google.gson.JsonObject? =
        get(key)?.takeIf { it.isJsonObject }?.asJsonObject

    private fun com.google.gson.JsonObject.array(key: String): com.google.gson.JsonArray? =
        get(key)?.takeIf { it.isJsonArray }?.asJsonArray

    private fun com.google.gson.JsonObject.str(key: String): String {
        val value = get(key) ?: return ""
        if (!value.isJsonPrimitive || value.isJsonNull) return ""
        return runCatching { value.asString }.getOrDefault("").trim()
    }
}
