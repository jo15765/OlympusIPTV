package com.olympus.iptv.playlist

import android.os.Process
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

enum class CatalogKind { LIVE, MOVIES, SHOWS }

/**
 * Three catalog pools. Live stays in the background scheduling group so the UI
 * thread keeps the box, and it gets the larger share of workers. Movies and
 * shows run beside it at a lower priority with a smaller pool.
 *
 * A 4-core TV box cannot parse 15 catalog streams at once without freezing.
 * Live is capped at 8, and movies and shows at 2 each, which also leaves room
 * on the shared guide connection for a guide refresh during the pull.
 */
object CatalogLanes {
    private val lowHeap = Runtime.getRuntime().maxMemory() <= 268_435_456L
    private val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)

    val liveHttp: Int = if (lowHeap || cores <= 2) 2 else (cores * 2).coerceIn(4, 8)
    val libraryHttp: Int = if (lowHeap || cores <= 2) 1 else 2
    val liveParse: Int = if (lowHeap) 1 else (cores - 1).coerceIn(2, 3)
    val libraryParse: Int = 1

    private val kindLocal = ThreadLocal<CatalogKind?>()

    private val liveDispatcher = pool(
        "catalog-live",
        liveHttp,
        Process.THREAD_PRIORITY_BACKGROUND,
        CatalogKind.LIVE
    )
    private val movieDispatcher = pool(
        "catalog-movies",
        libraryHttp,
        Process.THREAD_PRIORITY_BACKGROUND + Process.THREAD_PRIORITY_LESS_FAVORABLE,
        CatalogKind.MOVIES
    )
    private val showDispatcher = pool(
        "catalog-shows",
        libraryHttp,
        Process.THREAD_PRIORITY_BACKGROUND + Process.THREAD_PRIORITY_LESS_FAVORABLE,
        CatalogKind.SHOWS
    )

    fun dispatcher(kind: CatalogKind): CoroutineDispatcher = when (kind) {
        CatalogKind.LIVE -> liveDispatcher
        CatalogKind.MOVIES -> movieDispatcher
        CatalogKind.SHOWS -> showDispatcher
    }

    fun currentDispatcher(): CoroutineDispatcher =
        kindLocal.get()?.let { dispatcher(it) } ?: kotlinx.coroutines.Dispatchers.IO

    fun mark(kind: CatalogKind) {
        kindLocal.set(kind)
    }

    fun httpWorkers(): Int = when (kindLocal.get()) {
        CatalogKind.LIVE -> liveHttp
        CatalogKind.MOVIES, CatalogKind.SHOWS -> libraryHttp
        null -> 4
    }

    fun parseWorkers(): Int = when (kindLocal.get()) {
        CatalogKind.LIVE -> liveParse
        CatalogKind.MOVIES, CatalogKind.SHOWS -> libraryParse
        null -> (cores - 1).coerceIn(2, 4)
    }

    fun parsePriority(): Int = if (kindLocal.get() == CatalogKind.LIVE) {
        Process.THREAD_PRIORITY_BACKGROUND
    } else {
        Process.THREAD_PRIORITY_BACKGROUND + Process.THREAD_PRIORITY_LESS_FAVORABLE
    }

    private fun pool(
        name: String,
        size: Int,
        priority: Int,
        kind: CatalogKind
    ): CoroutineDispatcher {
        val threads = ThreadPoolExecutor(
            size,
            size,
            30L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue()
        ) { runnable ->
            Thread({
                runCatching { Process.setThreadPriority(priority) }
                kindLocal.set(kind)
                runnable.run()
            }, name).apply { isDaemon = true }
        }
        threads.allowCoreThreadTimeOut(true)
        return threads.asCoroutineDispatcher()
    }
}
