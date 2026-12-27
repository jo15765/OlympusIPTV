package com.olympus.iptv.playlist

import com.olympus.iptv.data.Channel
import com.olympus.iptv.data.ContentKind
import com.olympus.iptv.data.PlaylistType
import com.olympus.iptv.data.SavedPlaylist

object LiveStreamUrl {
    private val xtreamLivePlaylist = Regex(
        """/live/[^/]+/[^/]+/[^/?#]+\.m3u8$""",
        RegexOption.IGNORE_CASE
    )
    private val xtreamCredentialPath = Regex(
        """/(live|movie|series)/[^/]+/[^/]+/""",
        RegexOption.IGNORE_CASE
    )

    fun playable(channel: Channel, playlist: SavedPlaylist? = null): String =
        playable(channel.kind, channel.seriesId, channel.streamUrl, playlist)

    fun playable(
        kind: ContentKind,
        seriesId: String?,
        url: String,
        playlist: SavedPlaylist? = null
    ): String {
        val rewritten = rewriteCredentials(url, playlist)
        if (kind != ContentKind.LIVE || !seriesId.isNullOrBlank() || rewritten.isBlank()) return rewritten
        val path = rewritten.substringBefore('?').substringBefore('#')
        if (!xtreamLivePlaylist.containsMatchIn(path)) return rewritten
        val swapped = path.dropLast(5) + ".ts"
        if (!rewritten.contains('?')) return swapped
        val query = rewritten.substringAfter('?', "")
        return if (query.isEmpty()) swapped else "$swapped?$query"
    }

    fun rewriteCredentials(url: String, playlist: SavedPlaylist?): String {
        if (url.isBlank() || playlist == null || playlist.type != PlaylistType.XTREAM) return url
        val user = playlist.xtreamUsername?.trim().orEmpty().ifBlank { playlist.username?.trim().orEmpty() }
        val pass = playlist.xtreamPassword?.trim().orEmpty().ifBlank { playlist.password?.trim().orEmpty() }
        if (user.isBlank() || pass.isBlank()) return url
        val match = xtreamCredentialPath.find(url) ?: return url
        val kind = match.groupValues[1]
        return url.replaceRange(match.range, "/$kind/$user/$pass/")
    }
}
