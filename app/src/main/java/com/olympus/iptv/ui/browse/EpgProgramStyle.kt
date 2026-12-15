package com.olympus.iptv.ui.browse

import android.content.Context
import androidx.annotation.ColorInt
import com.olympus.iptv.R
import com.olympus.iptv.data.Channel
import com.olympus.iptv.data.EpgProgram
import com.olympus.iptv.playlist.EpgUtils
import java.util.Locale

enum class EpgKind {
    LIVE,
    NEW,
    SPORTS,
    MOVIE,
    OTHER
}

object EpgProgramStyle {
    class Palette(context: Context) {
        @ColorInt val bg: Int = context.getColor(R.color.bg)
        @ColorInt val textPrimary: Int = context.getColor(R.color.text_primary)
        @ColorInt val focusFill: Int = context.getColor(R.color.focus)
        @ColorInt val focusStroke: Int = context.getColor(R.color.accent)
        private val fills = IntArray(EpgKind.entries.size) { idx ->
            fill(context, EpgKind.entries[idx], focused = false)
        }
        private val strokes = IntArray(EpgKind.entries.size) { idx ->
            stroke(context, EpgKind.entries[idx], focused = false)
        }

        @ColorInt
        fun fill(kind: EpgKind, focused: Boolean): Int =
            if (focused) focusFill else fills[kind.ordinal]

        @ColorInt
        fun stroke(kind: EpgKind, focused: Boolean): Int =
            if (focused) focusStroke else strokes[kind.ordinal]
    }

    fun kind(program: EpgProgram, channel: Channel, now: Long = EpgUtils.now()): EpgKind {
        val title = program.title
        val chName = channel.name
        val group = channel.groupTitle
        if (containsAny(title, chName, group, SPORTS)) return EpgKind.SPORTS
        if (containsAny(title, chName, group, MOVIE)) return EpgKind.MOVIE
        if (containsAny(title, chName, group, NEW) ||
            (containsIgnoreCase(title, chName, group, "new") && episodeBadge(title) != null)
        ) {
            return EpgKind.NEW
        }
        if (now >= program.startMillis && now < program.endMillis) return EpgKind.LIVE
        return EpgKind.OTHER
    }

    private fun containsIgnoreCase(a: String, b: String, c: String?, needle: String): Boolean =
        a.contains(needle, ignoreCase = true) ||
            b.contains(needle, ignoreCase = true) ||
            (c != null && c.contains(needle, ignoreCase = true))

    private fun containsAny(a: String, b: String, c: String?, terms: List<String>): Boolean {
        for (i in terms.indices) {
            val term = terms[i]
            if (a.contains(term, ignoreCase = true) ||
                b.contains(term, ignoreCase = true) ||
                (c != null && c.contains(term, ignoreCase = true))
            ) {
                return true
            }
        }
        return false
    }

    fun pill(kind: EpgKind): String? = when (kind) {
        EpgKind.LIVE -> "LIVE"
        EpgKind.NEW -> "NEW"
        EpgKind.SPORTS -> "SPORTS"
        EpgKind.MOVIE -> "MOVIE"
        EpgKind.OTHER -> null
    }

    fun episodeBadge(title: String): String? {
        val match = EPISODE.find(title) ?: EPISODE_X.find(title) ?: return null
        val season = match.groupValues.getOrNull(1)?.toIntOrNull() ?: return null
        val episode = match.groupValues.getOrNull(2)?.toIntOrNull() ?: return null
        return "S%02dE%02d".format(Locale.US, season, episode)
    }

    @ColorInt
    fun fill(context: Context, kind: EpgKind, focused: Boolean): Int {
        if (focused) return context.getColor(R.color.focus)
        return context.getColor(
            when (kind) {
                EpgKind.LIVE -> R.color.epg_live
                EpgKind.NEW -> R.color.epg_new
                EpgKind.SPORTS -> R.color.epg_sports
                EpgKind.MOVIE -> R.color.epg_movie
                EpgKind.OTHER -> R.color.bg_elevated
            }
        )
    }

    @ColorInt
    fun stroke(context: Context, kind: EpgKind, focused: Boolean): Int {
        if (focused) return context.getColor(R.color.accent)
        return context.getColor(
            when (kind) {
                EpgKind.LIVE -> R.color.epg_live_stroke
                EpgKind.NEW -> R.color.epg_new_stroke
                EpgKind.SPORTS -> R.color.epg_sports_stroke
                EpgKind.MOVIE -> R.color.epg_movie_stroke
                EpgKind.OTHER -> R.color.stroke
            }
        )
    }

    private val EPISODE = Regex("""(?i)\bS(\d{1,2})\s*E(\d{1,3})\b""")
    private val EPISODE_X = Regex("""(?i)\b(\d{1,2})x(\d{1,3})\b""")
    private val SPORTS = listOf(
        "sport", "espn", "dazn", "nfl", "nba", "mlb", "nhl", "ufc", "mma",
        "soccer", "football", "baseball", "hockey", "tennis", "golf", "f1", "racing"
    )
    private val MOVIE = listOf("movie", "film", "cinema", "feature")
    private val NEW = listOf("premiere", "new episode", "season premiere", "series premiere", "brand new")
}