package com.olympus.iptv.playlist

import com.olympus.iptv.data.Category
import com.olympus.iptv.data.Channel
import com.olympus.iptv.data.ContentKind
import java.io.BufferedReader
import java.io.StringReader
import java.util.UUID

data class M3uPlaylist(
    val channels: List<Channel>,
    val categories: List<Category>,
    val epgUrl: String? = null
)

object M3uParser {
    fun parse(content: String): M3uPlaylist =
        parse(BufferedReader(StringReader(content)))

    fun parse(reader: BufferedReader): M3uPlaylist {
        var epgUrl: String? = null
        val channels = mutableListOf<Channel>()
        var pendingInfo: ExtInf? = null
        var userAgent: String? = null
        var referer: String? = null

        while (true) {
            val raw = reader.readLine() ?: break
            val line = raw.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXTVLCOPT", ignoreCase = true) -> {
                    val colon = line.indexOf(':')
                    if (colon >= 0) {
                        val body = line.substring(colon + 1).trim()
                        val eq = body.indexOf('=')
                        if (eq > 0) {
                            val key = body.substring(0, eq).trim()
                            val value = body.substring(eq + 1).trim()
                            if (key.equals("http-user-agent", ignoreCase = true)) {
                                userAgent = value.ifBlank { null }
                            } else if (key.equals("http-referrer", ignoreCase = true) ||
                                key.equals("http-referer", ignoreCase = true)
                            ) {
                                referer = value.ifBlank { null }
                            }
                        }
                    }
                }
                line.startsWith("#EXTM3U", ignoreCase = true) -> {
                    epgUrl = scanHeaderEpgUrl(line)
                }
                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    pendingInfo = parseExtInf(line)
                }
                line.startsWith("#") -> Unit
                else -> {
                    val info = pendingInfo
                    val name = info?.name?.ifBlank { line } ?: line
                    val group = info?.groupTitle?.ifBlank { null } ?: "Uncategorized"
                    val tvgId = info?.tvgId?.ifBlank { null }
                    channels += Channel(
                        id = tvgId ?: UUID.randomUUID().toString(),
                        name = name,
                        streamUrl = line,
                        logoUrl = info?.logo,
                        groupTitle = group,
                        categoryId = group,
                        kind = ContentKind.LIVE,
                        epgChannelId = tvgId,
                        catchupType = info?.catchupType,
                        catchupSource = info?.catchupSource,
                        catchupDays = info?.catchupDays,
                        userAgent = userAgent,
                        httpReferer = referer
                    )
                    pendingInfo = null
                    userAgent = null
                    referer = null
                }
            }
        }

        val categorySet = LinkedHashSet<String>()
        for (channel in channels) {
            channel.groupTitle?.let { categorySet.add(it) }
        }
        val categories = categorySet
            .sorted()
            .map { Category(id = it, name = it, kind = ContentKind.LIVE) }

        return M3uPlaylist(channels = channels, categories = categories, epgUrl = epgUrl)
    }

    private fun scanHeaderEpgUrl(line: String): String? {
        var urlTvg: String? = null
        var xTvgUrl: String? = null
        var tvgUrl: String? = null
        scanAttributes(line, line.length) { key, value ->
            when {
                key.equals("url-tvg", ignoreCase = true) -> urlTvg = value
                key.equals("x-tvg-url", ignoreCase = true) -> xTvgUrl = value
                key.equals("tvg-url", ignoreCase = true) -> tvgUrl = value
            }
        }
        return urlTvg ?: xTvgUrl ?: tvgUrl
    }

    private fun parseExtInf(line: String): ExtInf {
        val comma = line.lastIndexOf(',')
        val name = if (comma >= 0) line.substring(comma + 1).trim() else "Channel"
        val attrEnd = if (comma >= 0) comma else line.length
        var tvgId: String? = null
        var logo: String? = null
        var groupTitle: String? = null
        var catchupType: String? = null
        var catchupSource: String? = null
        var catchupDaysAttr: String? = null
        var timeshiftAttr: String? = null
        scanAttributes(line, attrEnd) { key, value ->
            when {
                key.equals("tvg-id", ignoreCase = true) -> tvgId = value
                key.equals("tvg-logo", ignoreCase = true) -> logo = value
                key.equals("group-title", ignoreCase = true) -> groupTitle = value
                key.equals("catchup", ignoreCase = true) -> catchupType = value.takeIf { it.isNotBlank() }
                key.equals("catchup-source", ignoreCase = true) -> catchupSource = value.takeIf { it.isNotBlank() }
                key.equals("catchup-days", ignoreCase = true) -> catchupDaysAttr = value
                key.equals("timeshift", ignoreCase = true) -> timeshiftAttr = value
            }
        }
        val days = catchupDaysAttr?.toIntOrNull() ?: timeshiftAttr?.toIntOrNull()
        return ExtInf(
            name = name,
            tvgId = tvgId,
            logo = logo,
            groupTitle = groupTitle,
            catchupType = catchupType,
            catchupSource = catchupSource,
            catchupDays = days
        )
    }

    private inline fun scanAttributes(
        line: String,
        end: Int,
        onAttr: (key: String, value: String) -> Unit
    ) {
        var i = 0
        while (i < end) {
            val eq = line.indexOf('=', i)
            if (eq <= 0 || eq + 1 >= end) break
            if (line[eq + 1] != '"') {
                i = eq + 1
                continue
            }
            var keyStart = eq - 1
            while (keyStart >= 0 && isAttrKeyChar(line[keyStart])) keyStart--
            keyStart++
            val valStart = eq + 2
            val valEnd = line.indexOf('"', valStart)
            if (valEnd < 0 || valEnd >= end) break
            if (keyStart < eq) {
                onAttr(line.substring(keyStart, eq), line.substring(valStart, valEnd))
            }
            i = valEnd + 1
        }
    }

    private fun isAttrKeyChar(ch: Char): Boolean =
        ch.isLetterOrDigit() || ch == '_' || ch == '-'

    private data class ExtInf(
        val name: String,
        val tvgId: String?,
        val logo: String?,
        val groupTitle: String?,
        val catchupType: String?,
        val catchupSource: String?,
        val catchupDays: Int?
    )
}
