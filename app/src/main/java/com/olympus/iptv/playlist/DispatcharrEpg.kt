package com.olympus.iptv.playlist

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.olympus.iptv.data.EpgProgram
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Parses Dispatcharr `/api/epg/grid/` JSON into listings keyed by tvg id
 * and channel id. Written from the public grid shape.
 */
object DispatcharrEpg {
    fun parse(body: String): Map<String, List<EpgProgram>> {
        if (body.isBlank()) return emptyMap()
        val root = runCatching { JsonParser.parseString(body) }.getOrNull() ?: return emptyMap()
        val rows = when {
            root.isJsonArray -> root.asJsonArray
            root.isJsonObject && root.asJsonObject.get("data")?.isJsonArray == true ->
                root.asJsonObject.getAsJsonArray("data")
            root.isJsonObject && root.asJsonObject.get("results")?.isJsonArray == true ->
                root.asJsonObject.getAsJsonArray("results")
            else -> return emptyMap()
        }
        val out = LinkedHashMap<String, MutableList<EpgProgram>>()
        for (item in rows) {
            if (!item.isJsonObject) continue
            val row = item.asJsonObject
            val start = timeMs(row.get("start_time") ?: row.get("start")) ?: continue
            val end = timeMs(row.get("end_time") ?: row.get("end")) ?: continue
            if (end <= start) continue
            val title = text(row, "title").ifBlank { text(row, "sub_title") }
            if (title.isBlank()) continue
            val program = EpgProgram(
                title = title,
                startMillis = start,
                endMillis = end,
                description = text(row, "description").takeIf { it.isNotBlank() }
            )
            for (key in keys(row)) {
                out.getOrPut(key) { ArrayList() }.add(program)
            }
        }
        return out.mapValues { (_, list) -> list.sortedBy { it.startMillis } }
    }

    private fun keys(row: JsonObject): List<String> {
        val keys = LinkedHashSet<String>()
        text(row, "tvg_id").takeIf { it.isNotBlank() }?.let { keys.add(it) }
        text(row, "channel").takeIf { it.isNotBlank() }?.let { keys.add(it) }
        text(row, "channel_id").takeIf { it.isNotBlank() }?.let { keys.add(it) }
        return keys.toList()
    }

    private fun text(row: JsonObject, key: String): String {
        val value = row.get(key) ?: return ""
        if (!value.isJsonPrimitive) return ""
        return value.asString.trim()
    }

    private fun timeMs(value: JsonElement?): Long? {
        if (value == null || !value.isJsonPrimitive) return null
        val primitive = value.asJsonPrimitive
        if (primitive.isNumber) {
            val raw = primitive.asLong
            return if (raw < 1_000_000_000_000L) raw * 1000L else raw
        }
        return parseTime(primitive.asString)
    }

    private fun parseTime(value: String): Long? {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.all { it.isDigit() }) {
            val raw = trimmed.toLongOrNull() ?: return null
            return if (raw < 1_000_000_000_000L) raw * 1000L else raw
        }
        for (format in isoFormats.get().orEmpty()) {
            val parsed = runCatching { format.parse(trimmed)?.time }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    private val isoFormats = object : ThreadLocal<List<SimpleDateFormat>>() {
        override fun initialValue(): List<SimpleDateFormat> = listOf(
            iso("yyyy-MM-dd'T'HH:mm:ssX"),
            iso("yyyy-MM-dd'T'HH:mm:ss.SSSX"),
            iso("yyyy-MM-dd'T'HH:mm:ssXXX"),
            iso("yyyy-MM-dd'T'HH:mm:ss.SSSXXX"),
            iso("yyyy-MM-dd HH:mm:ss")
        )
    }

    private fun iso(pattern: String): SimpleDateFormat =
        SimpleDateFormat(pattern, Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
}
