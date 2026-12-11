package com.olympus.iptv.playlist

import com.olympus.iptv.data.Category
import java.util.Locale

object DispatcharrGroups {
    fun isFavorites(title: String?): Boolean {
        if (title.isNullOrBlank()) return false
        var name = title.trim().lowercase(Locale.US).trim('_', ' ', '*', '★', '|', '-', '.', '–', '—')
        while (name.startsWith("_") || name.startsWith("*")) name = name.drop(1).trim()
        return name == "favorites" || name == "favourites"
    }
}

object LiveGroupOrder {
    private val pinned = listOf(
        "local abc",
        "local cbs",
        "local cw & my",
        "local fox",
        "local ind",
        "local nbc",
        "local pbs",
        "ncaa baseball",
        "ncaa mens basketball",
        "ncaaf",
        "nhl",
        "nfhs network",
        "sec+ / acc extra",
        "espn+",
        "disney+ events"
    )
    private val rank = pinned.withIndex().associate { it.value to it.index }

    fun arrange(groups: List<Category>): List<Category> {
        if (groups.size < 2) return groups
        val named = ArrayList<Pair<Int, Category>>()
        val nfl = ArrayList<Pair<String, Category>>()
        val adult = ArrayList<Pair<String, Category>>()
        val rest = ArrayList<Pair<String, Category>>()
        for (group in groups) {
            val key = fold(group.name)
            when {
                rank.containsKey(key) -> named.add(rank.getValue(key) to group)
                key.startsWith("nfl") -> nfl.add(key to group)
                key.startsWith("18+") || group.id == AdultGroup.GROUP_ID -> adult.add(key to group)
                else -> rest.add(key to group)
            }
        }
        named.sortBy { it.first }
        nfl.sortBy { it.first }
        rest.sortBy { it.first }
        adult.sortBy { it.first }
        val nflGroups = nfl.map { it.second }
        val restGroups = rest.map { it.second }
        val adultGroups = adult.map { it.second }
        val block = named.map { it.second } + nflGroups
        val at = rest.indexOfFirst { isCatchup(it.second.name) }
        val body = if (at < 0) {
            block + restGroups
        } else {
            val next = ArrayList<Category>(rest.size + block.size)
            for (index in 0..at) next.add(restGroups[index])
            next.addAll(block)
            for (index in at + 1 until rest.size) next.add(restGroups[index])
            next
        }
        return body + adultGroups
    }

    private val spaces = Regex("\\s+")

    fun isCatchup(title: String?): Boolean {
        val key = fold(title ?: return false)
        return key == "catch-up" || key == "catchup" || key == "catch up" ||
            key.startsWith("catch-up ") || key.startsWith("catchup ") || key.startsWith("catch up ")
    }

    private fun fold(title: String): String =
        title.lowercase(Locale.US)
            .replace("'", "")
            .replace("\u2019", "")
            .replace(spaces, " ")
            .trim()
}
