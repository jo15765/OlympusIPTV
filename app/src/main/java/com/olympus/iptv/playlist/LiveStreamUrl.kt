package com.olympus.iptv.playlist

import com.olympus.iptv.data.Channel
import com.olympus.iptv.data.ContentKind

object LiveStreamUrl {
    private val xtreamLivePlaylist = Regex(
        """/live/[^/]+/[^/]+/[^/?#]+\.m3u8$""",
        RegexOption.IGNORE_CASE
    )

    fun playable(channel: Channel): String =
        playable(channel.kind, channel.seriesId, channel.streamUrl)

    fun playable(kind: ContentKind, seriesId: String?, url: String): String {
        if (kind != ContentKind.LIVE || !seriesId.isNullOrBlank() || url.isBlank()) return url
        val path = url.substringBefore('?').substringBefore('#')
        if (!xtreamLivePlaylist.containsMatchIn(path)) return url
        val swapped = path.dropLast(5) + ".ts"
        if (!url.contains('?')) return swapped
        val query = url.substringAfter('?', "")
        return if (query.isEmpty()) swapped else "$swapped?$query"
    }
}
