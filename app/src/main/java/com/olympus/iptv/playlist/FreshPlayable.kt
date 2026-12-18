package com.olympus.iptv.playlist

import com.olympus.iptv.data.SavedPlaylist
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

object FreshPlayable {
    suspend fun filter(
        @Suppress("UNUSED_PARAMETER") filesDir: File,
        playlist: SavedPlaylist,
        catalogDb: CatalogDb,
        cards: List<CatalogDb.FreshTitle>
    ): List<CatalogDb.FreshTitle> {
        if (cards.isEmpty()) return emptyList()
        return withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val misses = catalogDb.freshMisses(playlist.id, now)
            val vodIds = ArrayList<String>()
            val seriesIds = ArrayList<String>()
            for (card in cards) {
                if (catalogDb.freshIdKey(card.bucket, card.id) in misses) continue
                if (card.bucket == CatalogDb.SERIES) seriesIds.add(card.id) else vodIds.add(card.id)
            }
            val vod = catalogDb.readChannelsByIds(playlist.id, CatalogDb.VOD, vodIds).associateBy { it.id }
            val series = catalogDb.readChannelsByIds(playlist.id, CatalogDb.SERIES, seriesIds).associateBy { it.id }
            val kept = ArrayList<CatalogDb.FreshTitle>(cards.size)
            val newMisses = ArrayList<String>()
            val recovered = ArrayList<String>()
            for (card in cards) {
                val key = catalogDb.freshIdKey(card.bucket, card.id)
                if (key in misses) continue
                val ok = if (card.bucket == CatalogDb.SERIES) {
                    val channel = series[card.id]
                    val seriesId = channel?.seriesId?.takeIf { it.isNotBlank() } ?: channel?.id
                    !seriesId.isNullOrBlank()
                } else {
                    !vod[card.id]?.streamUrl.isNullOrBlank()
                }
                if (ok) {
                    kept.add(card)
                    recovered.add(key)
                } else {
                    newMisses.add(key)
                }
            }
            if (newMisses.isNotEmpty()) {
                catalogDb.saveFreshMisses(playlist.id, newMisses, now + CatalogDb.FRESH_MISS_TTL_MS)
            }
            if (recovered.isNotEmpty()) catalogDb.clearFreshMisses(playlist.id, recovered)
            kept
        }
    }
}
