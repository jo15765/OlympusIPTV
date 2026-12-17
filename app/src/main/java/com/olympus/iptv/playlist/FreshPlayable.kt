package com.olympus.iptv.playlist

import com.olympus.iptv.data.SavedPlaylist
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File

object FreshPlayable {
    private val gate = Semaphore(4)

    suspend fun filter(
        filesDir: File,
        playlist: SavedPlaylist,
        catalogDb: CatalogDb,
        cards: List<CatalogDb.FreshTitle>
    ): List<CatalogDb.FreshTitle> {
        if (cards.isEmpty()) return emptyList()
        return coroutineScope {
            cards.map { card ->
                async(Dispatchers.IO) {
                    gate.withPermit {
                        if (playable(playlist, catalogDb, card)) card else null
                    }
                }
            }.awaitAll().filterNotNull()
        }
    }

    private suspend fun playable(
        playlist: SavedPlaylist,
        catalogDb: CatalogDb,
        card: CatalogDb.FreshTitle
    ): Boolean = withContext(Dispatchers.IO) {
        if (card.bucket == CatalogDb.SERIES) {
            val channel = runCatching {
                catalogDb.readChannel(playlist.id, CatalogDb.SERIES, card.id)
            }.getOrNull() ?: return@withContext false
            val seriesId = channel.seriesId?.takeIf { it.isNotBlank() } ?: channel.id
            return@withContext seriesId.isNotBlank()
        }
        val channel = runCatching {
            catalogDb.readChannel(playlist.id, card.bucket, card.id)
        }.getOrNull()
        !channel?.streamUrl.isNullOrBlank()
    }
}
