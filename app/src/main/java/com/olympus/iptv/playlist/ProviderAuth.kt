package com.olympus.iptv.playlist

import com.google.gson.JsonParser
import com.olympus.iptv.data.PlaylistType
import com.olympus.iptv.data.SavedPlaylist

enum class ProviderLoginState {
    UNKNOWN,
    OK,
    INVALID,
    UNREACHABLE
}

object ProviderAuth {
    fun classifyXtream(httpCode: Int, body: String): ProviderLoginState {
        if (httpCode == 401 || httpCode == 403) return ProviderLoginState.INVALID
        if (httpCode !in 200..299) return ProviderLoginState.UNREACHABLE
        val text = body.trim()
        if (text.isEmpty()) return ProviderLoginState.UNREACHABLE
        val root = runCatching { JsonParser.parseString(text) }.getOrNull()
            ?: return ProviderLoginState.UNREACHABLE
        if (!root.isJsonObject) return ProviderLoginState.UNREACHABLE
        val obj = root.asJsonObject
        val error = obj.get("error")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        if (error.contains("unauthor", ignoreCase = true) ||
            error.contains("invalid", ignoreCase = true)
        ) {
            return ProviderLoginState.INVALID
        }
        val info = obj.getAsJsonObject("user_info") ?: return ProviderLoginState.INVALID
        val auth = info.get("auth")?.let { value ->
            when {
                value.isJsonPrimitive && value.asJsonPrimitive.isNumber -> value.asInt.toString()
                value.isJsonPrimitive -> value.asString
                else -> null
            }
        }
        val status = info.get("status")?.takeIf { it.isJsonPrimitive }?.asString
        return if (auth == "1" || status.equals("Active", ignoreCase = true)) {
            ProviderLoginState.OK
        } else {
            ProviderLoginState.INVALID
        }
    }

    fun classifyHttp(httpCode: Int): ProviderLoginState {
        if (httpCode == 401 || httpCode == 403) return ProviderLoginState.INVALID
        if (httpCode in 200..299) return ProviderLoginState.OK
        return ProviderLoginState.UNREACHABLE
    }

    suspend fun check(playlist: SavedPlaylist): ProviderLoginState {
        return when (playlist.type) {
            PlaylistType.XTREAM -> XtreamClient(XtreamClient.sharedHttp).checkLogin(playlist)
            PlaylistType.M3U -> PlaylistLoader().checkLogin(playlist)
        }
    }
}
