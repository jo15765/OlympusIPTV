package com.olympus.iptv.ui.browse

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.olympus.iptv.ui.browse.BrowseActivity.GuideMenu
import com.olympus.iptv.ui.browse.BrowseActivity.GuideSection
import com.olympus.iptv.ui.browse.BrowseActivity.Companion.CARD_SPAN
import com.olympus.iptv.ui.browse.BrowseActivity.Companion.PAGE_SIZE_TV
import com.olympus.iptv.ui.browse.BrowseActivity.Companion.PAGE_SIZE_PHONE
import com.olympus.iptv.ui.browse.BrowseActivity.Companion.PAGE_SIZE_HUGE
import com.olympus.iptv.ui.browse.BrowseActivity.Companion.LARGE_LIVE_GROUP
import com.olympus.iptv.ui.browse.BrowseActivity.Companion.HUGE_PREFETCH_REMAIN
import com.olympus.iptv.ui.browse.BrowseActivity.Companion.DEFAULT_PREFETCH_REMAIN
import com.olympus.iptv.ui.browse.BrowseActivity.Companion.MAX_EMPTY_PAGE_SKIPS
import com.olympus.iptv.ui.browse.BrowseActivity.Companion.FOCUS_SETTLE_MS
import com.olympus.iptv.ui.browse.BrowseActivity.Companion.EPG_CACHE_CAP
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.os.Looper
import android.os.Process
import android.text.Editable
import android.text.TextWatcher
import android.net.Uri
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.widget.LinearLayout
import android.widget.TextView
import com.olympus.iptv.BuildConfig
import androidx.transition.AutoTransition
import androidx.transition.TransitionManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.MediaItem
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.recyclerview.widget.LinearLayoutManager
import com.olympus.iptv.OlympusIptvApp
import com.olympus.iptv.R
import com.olympus.iptv.vpn.AppTunnel
import com.olympus.iptv.vpn.TunnelState
import com.olympus.iptv.vpn.VpnUi
import com.olympus.iptv.data.Category
import com.olympus.iptv.data.Channel
import com.olympus.iptv.data.ChannelNames
import com.olympus.iptv.data.ContentKind
import com.olympus.iptv.data.Favorites
import com.olympus.iptv.data.EpgNowNext
import com.olympus.iptv.data.EpgProgram
import com.olympus.iptv.data.LineupConfig
import com.olympus.iptv.data.ListOrder
import com.olympus.iptv.data.PlaylistStore
import com.olympus.iptv.data.PlaylistType
import com.olympus.iptv.data.SavedPlaylist
import com.olympus.iptv.data.ShowNames
import com.olympus.iptv.data.WatchEntry
import com.olympus.iptv.databinding.ActivityBrowseBinding
import com.olympus.iptv.playlist.CatalogDb
import com.olympus.iptv.playlist.CatchupUrls
import com.olympus.iptv.playlist.CountryIndex
import com.olympus.iptv.playlist.EpisodeCache
import com.olympus.iptv.playlist.EpisodeSequence
import com.olympus.iptv.playlist.EpgRepository
import com.olympus.iptv.playlist.EpgUtils
import com.olympus.iptv.playlist.LineupApplier
import com.olympus.iptv.playlist.LiveGroupOrder
import com.olympus.iptv.remind.RemindPrompt
import com.olympus.iptv.remind.ReminderStore
import com.olympus.iptv.playlist.GroupLock
import com.olympus.iptv.playlist.LineupClient
import com.olympus.iptv.playlist.LoadedPlaylist
import com.olympus.iptv.playlist.PinAlert
import com.olympus.iptv.playlist.PlaylistLoader
import com.olympus.iptv.playlist.WatchmodeException
import com.olympus.iptv.playlist.TitleRatings
import com.olympus.iptv.playlist.XtreamClient
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.olympus.iptv.record.RecordActivity
import com.olympus.iptv.record.RecordPrompt
import com.olympus.iptv.record.RecordingService
import com.olympus.iptv.ui.FocusMotion
import com.olympus.iptv.ui.Haptics
import com.olympus.iptv.ui.epg.EpgEditsFragment
import com.olympus.iptv.ui.epg.ParentalFragment
import com.olympus.iptv.ui.epg.SanitizeFragment
import com.olympus.iptv.ui.login.LoginActivity
import com.olympus.iptv.ui.player.PlayerActivity
import com.olympus.iptv.ui.player.SeriesPlay
import com.olympus.iptv.ui.search.SearchActivity
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.NumberFormat

internal fun BrowseActivity.applyFavorites(ids: List<String>) {
        val changed = ids != favoriteOrder
        invalidateTopWatchedCache()
        favoriteOrder.clear()
        favoriteOrder.addAll(ids)
        favoriteIds.clear()
        favoriteIds.addAll(ids)
        favoritesLoaded = true
        warmFavoriteAndRecentEpg()
        updateGroupClock(force = true)
        val favoritesOpen = selectedCategoryId == PlaylistLoader.FAVORITES_ID &&
            binding.contentColumn.visibility == View.VISIBLE
        if (favoritesOpen && (changed || visibleChannels.isEmpty())) {
            showChannels()
        }
    }

internal fun BrowseActivity.updateGroupClock(force: Boolean = false) {
        if (!viewReady()) return
        if (section != GuideSection.TV || binding.groupColumn.visibility != View.VISIBLE || binding.programPane.visibility == View.VISIBLE) {
            binding.groupClock.visibility = View.GONE
            groupClockMinute = Long.MIN_VALUE
            return
        }
        val now = System.currentTimeMillis()
        val minute = now / 60_000L
        if (!force && minute == groupClockMinute && binding.groupClock.visibility == View.VISIBLE) return
        groupClockMinute = minute
        binding.groupClock.text = groupClockFormat.format(Date(now))
        binding.groupClock.visibility = View.VISIBLE
    }

internal fun BrowseActivity.ensureSavedBuckets(force: Boolean) {
        if ((application as OlympusIptvApp).credentialsInvalid(playlist?.id)) return
        val moviesMissing = source?.vodCategories.isNullOrEmpty()
        val showsMissing = source?.seriesCategories.isNullOrEmpty()
        if (savedBucketsLoaded && !force && !moviesMissing && !showsMissing) return
        val id = playlist?.id ?: return
        savedBucketsLoaded = true
        loadSavedBuckets(id, (application as OlympusIptvApp).catalogDb)
    }

internal fun BrowseActivity.ensureLibrary(sectionNow: GuideSection) {
        if ((application as OlympusIptvApp).credentialsInvalid(playlist?.id)) return
        if (sectionNow == GuideSection.TV) return
        val saved = playlist ?: return
        if (saved.type != PlaylistType.XTREAM) return
        val shows = sectionNow == GuideSection.SHOWS
        val running = if (shows) showFill else movieFill
        if (running?.isActive == true) {
            if (section == sectionNow && viewReady()) showChannelWait(getString(R.string.library_loading))
            return
        }
        val job = lifecycleScope.launch {
            val app = application as OlympusIptvApp
            val bucket = if (shows) CatalogDb.SERIES else CatalogDb.VOD
            var storedNow = withContext(Dispatchers.IO) {
                app.catalogDb.readCategoriesOnly(saved.id, bucket)
            }
            var count = withContext(Dispatchers.IO) {
                app.catalogDb.bucketCount(saved.id, bucket)
            }
            if (storedNow.isEmpty() && count == 0) {
                val runningPull = app.catalogRefresh
                if (runningPull?.isActive == true) {
                    if (section == sectionNow && viewReady()) {
                        showChannelWait(getString(R.string.library_loading))
                    }
                    withTimeoutOrNull(180_000L) { runningPull.join() }
                    storedNow = withContext(Dispatchers.IO) {
                        app.catalogDb.readCategoriesOnly(saved.id, bucket)
                    }
                    count = withContext(Dispatchers.IO) {
                        app.catalogDb.bucketCount(saved.id, bucket)
                    }
                }
            }
            if (storedNow.isNotEmpty() || count > 0) {
                if (storedNow.isNotEmpty()) replaceBucket(bucket, storedNow, emptyList())
                if (shows) showsPending = false else moviesPending = false
                return@launch
            }
            if (app.catalogRefresh?.isActive == true) {
                if (shows) showsPending = true else moviesPending = true
                return@launch
            }
            if (shows) showsPending = true else moviesPending = true
            val named = if (shows) source?.seriesCategories.orEmpty() else source?.vodCategories.orEmpty()
            if (section == sectionNow && viewReady() && named.isEmpty()) {
                showChannelWait(getString(R.string.library_loading))
            }
            val client = XtreamClient()
            val library = if (shows) client.loadShows(saved) else client.loadMovies(saved)
            val failed = if (shows) library.seriesFailed else library.vodFailed
            val categories = if (shows) library.seriesCategories.orEmpty() else library.vodCategories
            val channels = if (shows) library.seriesChannels.orEmpty() else library.vodChannels
            if (categories.isNotEmpty() || channels.isNotEmpty()) {
                withContext(Dispatchers.IO) {
                    app.catalogDb.insertMissing(saved.id, bucket, categories, channels)
                }
            }
            if (shows) showsPending = false else moviesPending = false
            if (isDestroyed) return@launch
            val stored = withContext(Dispatchers.IO) { app.catalogDb.readCategoriesOnly(saved.id, bucket) }
            replaceBucket(bucket, stored, emptyList())
            if (failed && stored.isEmpty() && section == sectionNow && viewReady()) {
                val message = if (shows) library.seriesError else library.vodError
                showChannelWait(message?.takeIf { it.isNotBlank() } ?: getString(R.string.error_load))
            }
        }
        if (shows) showFill = job else movieFill = job
    }

internal fun BrowseActivity.loadSavedBuckets(playlistId: String, db: CatalogDb) {
        if ((application as OlympusIptvApp).credentialsInvalid(playlistId)) return
        lifecycleScope.launch {
            val started = SystemClock.elapsedRealtime()
            val movieReadMs = java.util.concurrent.atomic.AtomicLong()
            val showReadMs = java.util.concurrent.atomic.AtomicLong()
            val movieCategories: List<com.olympus.iptv.data.Category>
            val showCategories: List<com.olympus.iptv.data.Category>
            coroutineScope {
                val movies = async(Dispatchers.IO) {
                    val readStarted = SystemClock.elapsedRealtime()
                    db.readCategoriesOnly(playlistId, CatalogDb.VOD).also {
                        movieReadMs.set(SystemClock.elapsedRealtime() - readStarted)
                    }
                }
                val shows = async(Dispatchers.IO) {
                    val readStarted = SystemClock.elapsedRealtime()
                    db.readCategoriesOnly(playlistId, CatalogDb.SERIES).also {
                        showReadMs.set(SystemClock.elapsedRealtime() - readStarted)
                    }
                }
                movieCategories = movies.await()
                showCategories = shows.await()
                launch { replaceBucket(CatalogDb.VOD, movieCategories, emptyList()) }
                launch { replaceBucket(CatalogDb.SERIES, showCategories, emptyList()) }
            }
            val elapsed = SystemClock.elapsedRealtime() - started
            if (elapsed >= 1_000L || movieReadMs.get() >= 1_000L || showReadMs.get() >= 1_000L) {
                com.olympus.iptv.AppLog.info(
                    "Catalog",
                    "Saved categories took ${elapsed}ms " +
                        "(movies ${movieReadMs.get()}ms/${movieCategories.size}, " +
                        "shows ${showReadMs.get()}ms/${showCategories.size})"
                )
            }
            loadingFromDb = false
            val pullActive = (application as OlympusIptvApp).catalogRefresh?.isActive == true
            if (movieCategories.isNotEmpty() || !pullActive) moviesPending = false
            if (showCategories.isNotEmpty() || !pullActive) showsPending = false
            if (!isDestroyed && binding.groupColumn.visibility == View.VISIBLE && section != GuideSection.TV) {
                render(restoreFocus = false)
            }
        }
    }

internal suspend fun BrowseActivity.replaceBucket(
        bucket: String,
        categories: List<com.olympus.iptv.data.Category>,
        channels: List<Channel>
    ) {
        if (isDestroyed) return
        libraryMutex.withLock {
            if (isDestroyed) return@withLock
            val base = source ?: LoadedPlaylist(emptyList(), emptyList())
            val next = when (bucket) {
                CatalogDb.VOD -> base.copy(
                    vodCategories = categories,
                    vodChannels = channels,
                    vodLoadFailed = false,
                    vodLoadError = null
                )
                else -> base.copy(
                    seriesCategories = categories,
                    seriesChannels = channels,
                    seriesLoadFailed = false,
                    seriesLoadError = null
                )
            }
            val config = activeConfig
            if (bucket == CatalogDb.VOD) {
                moviesPending = false
                vodByCategory = emptyMap()
                vodById = emptyMap()
                vodIndexing = false
            }
            if (bucket == CatalogDb.SERIES) {
                showsPending = false
                seriesByCategory = emptyMap()
                seriesById = emptyMap()
                seriesIndexing = false
            }
            showCatalog(next, config, openGuide = false)
        }
    }

internal fun BrowseActivity.libraryHasItems(catalog: LoadedPlaylist): Boolean {
        return catalog.liveChannels.isNotEmpty() ||
            catalog.vodChannels.isNotEmpty() ||
            catalog.seriesChannels.orEmpty().isNotEmpty()
    }

internal fun BrowseActivity.persistLibrary(db: CatalogDb, playlistId: String, catalog: LoadedPlaylist) {
        db.insertMissing(playlistId, CatalogDb.LIVE, catalog.liveCategories, catalog.liveChannels)
        db.insertMissing(playlistId, CatalogDb.VOD, catalog.vodCategories, catalog.vodChannels)
        db.insertMissing(
            playlistId,
            CatalogDb.SERIES,
            catalog.seriesCategories.orEmpty(),
            catalog.seriesChannels.orEmpty()
        )
    }

internal fun BrowseActivity.storeBatch(
        db: CatalogDb,
        playlistId: String,
        bucket: String,
        channels: List<Channel>,
        tag: Boolean,
        known: MutableSet<String>,
        into: MutableList<Channel>? = null
    ): Int {
        if (channels.isEmpty()) return 0
        val fresh = ArrayList<Channel>()
        for (channel in channels) {
            if (channel.id !in known) fresh.add(channel)
        }
        if (fresh.isEmpty()) return 0
        val rows = if (tag) CountryIndex.tagChannels(fresh) else fresh
        val added = db.insertMissing(playlistId, bucket, emptyList(), rows)
        for (channel in added.channels) known.add(channel.id)
        if (into != null) into.addAll(added.channels)
        return added.channels.size
    }

internal class LiveRenames(
    val stored: HashMap<String, String>,
    val prefixes: List<String>,
    val suffixes: List<String>
) {
    val changed = ArrayList<Channel>()
    val hashes = HashMap<String, Int>()
}

internal fun BrowseActivity.renameBatch(
        db: CatalogDb,
        playlistId: String,
        channels: List<Channel>,
        book: LiveRenames
    ) {
        if (channels.isEmpty() || book.stored.isEmpty()) return
        val rules = book.prefixes.isNotEmpty() || book.suffixes.isNotEmpty()
        val stale = ArrayList<Channel>()
        val source = HashMap<String, Int>()
        for (channel in channels) {
            val held = book.stored[channel.id] ?: continue
            if (held == channel.name) continue
            if (channel.groupTitle?.contains("Teams", ignoreCase = true) == true) continue
            val wanted = if (rules) {
                com.olympus.iptv.data.NameStrip.apply(channel.name, book.prefixes, book.suffixes)
            } else {
                channel.name
            }
            if (wanted.isBlank() || held == wanted) continue
            if (com.olympus.iptv.data.NameImages.strip(held) == com.olympus.iptv.data.NameImages.strip(wanted)) continue
            stale.add(if (wanted == channel.name) channel else channel.copy(name = wanted))
            source[channel.id] = com.olympus.iptv.playlist.CatalogDelta.rowHash(channel)
        }
        if (stale.isEmpty()) return
        val updated = db.insertMissing(playlistId, CatalogDb.LIVE, emptyList(), CountryIndex.tagChannels(stale))
        for (channel in updated.channels) {
            book.stored[channel.id] = channel.name
            book.changed.add(channel)
            source[channel.id]?.let { book.hashes[channel.id] = it }
        }
    }

internal fun BrowseActivity.settleRenames(playlistId: String, book: LiveRenames?) {
        val renamed = book?.changed.orEmpty()
        if (renamed.isEmpty()) return
        val app = application as OlympusIptvApp
        val ids = HashSet<String>(renamed.size * 2)
        for (channel in renamed) {
            ids.add(channel.id)
            channel.epgChannelId?.takeIf { it.isNotBlank() }?.let { ids.add(it) }
        }
        runCatching { app.catalogDb.dropEpg(playlistId, ids) }.let { }
        app.epgRepository.forget(playlistId, ids)
        runCatching {
            val cache = com.olympus.iptv.playlist.CatalogCache(app)
            val hashes = cache.readHashes(playlistId, CatalogDb.LIVE)
            if (hashes.isNotEmpty()) {
                val next = HashMap(hashes)
                next.putAll(book?.hashes.orEmpty())
                cache.writeHashes(playlistId, CatalogDb.LIVE, next)
            }
        }.let { }
        com.olympus.iptv.AppLog.info("Catalog", "Refreshed the names of ${renamed.size} live channels")
    }

internal fun BrowseActivity.showRenamedLive(renamed: List<Channel>, reload: Boolean) {
        if (renamed.isEmpty() || isDestroyed || !viewReady()) return
        val ids = renamed.mapTo(HashSet(renamed.size)) { it.id }
        for (id in ids) epgCache.remove(id)
        if (guideReady()) programAdapter.forget(ids)
        guideEpgStamp = ""
        if (!reload || section != GuideSection.TV) return
        if (binding.contentColumn.visibility != View.VISIBLE) return
        val selected = selectedCategoryId ?: return
        val group = selectedCategoryName.trim()
        val touched = selected == PlaylistLoader.LIVE_EVENTS_ID ||
            visibleChannels.any { it.id in ids } ||
            renamed.any { channel ->
                channel.categoryId == selected ||
                    (group.isNotEmpty() && channel.groupTitle?.trim().equals(group, ignoreCase = true))
            }
        if (!touched) return
        holdChannelId = holdChannelId ?: visibleFocusId()
        showChannels()
    }

internal suspend inline fun <T> BrowseActivity.refreshResult(crossinline block: suspend () -> T): T? {
        return try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

internal suspend fun <T> BrowseActivity.pipeBatches(
        write: (List<Channel>) -> Unit,
        read: suspend ((List<Channel>) -> Unit) -> T
    ): T = coroutineScope {
        val incoming = kotlinx.coroutines.channels.Channel<List<Channel>>(4)
        val writer = launch(Dispatchers.IO) {
            val prior = Process.getThreadPriority(Process.myTid())
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            try {
                for (batch in incoming) write(batch)
            } finally {
                Process.setThreadPriority(prior)
            }
        }
        val result = try {
            read { batch ->
                kotlinx.coroutines.runBlocking { incoming.send(batch) }
            }
        } finally {
            incoming.close()
        }
        writer.join()
        result
    }

internal fun BrowseActivity.refreshPlaylist(quiet: Boolean = false) {
        val saved = playlist ?: return
        val app = application as OlympusIptvApp
        if (app.credentialsInvalid(saved.id)) {
            showProviderLoginRejected()
            return
        }
        if (app.playbackHoldsDevice()) {
            if (touchPrimary && viewReady()) {
                binding.groupsRefresh.isRefreshing = false
                binding.channelRefresh.isRefreshing = false
            }
            return
        }
        if (!app.beginCatalogPull()) {
            if (touchPrimary && viewReady()) {
                binding.groupsRefresh.isRefreshing = false
                binding.channelRefresh.isRefreshing = false
            }
            return
        }
        val db = app.catalogDb
        if (!quiet) {
            binding.refreshLine.visibility = View.VISIBLE
            binding.refreshLine.text = getString(R.string.refreshing_playlist)
            tightenNavRail()
        } else {
            showRefreshStatus(getString(R.string.refresh_checking))
        }
        val movieCountCb: (Int) -> Unit = if (quiet) ({}) else ::onMovieCount
        val moviePercentCb: (Int) -> Unit = if (quiet) ({}) else ::onMoviePercent
        val showCountCb: (Int) -> Unit = if (quiet) ({}) else ::onShowCount
        val showPercentCb: (Int) -> Unit = if (quiet) ({}) else ::onShowPercent
        val pull = app.appScope.launch(start = CoroutineStart.LAZY) {
            val previous = Process.getThreadPriority(Process.myTid())
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            var added = 0
            var reached = false
            val newLive = ArrayList<Category>()
            val newVod = ArrayList<Category>()
            val newSeries = ArrayList<Category>()
            val foundLive = ArrayList<Channel>()
            val foundVod = ArrayList<Channel>()
            val foundSeries = ArrayList<Channel>()
            val keepLive = if (quiet) foundLive else null
            val keepVod = if (quiet) foundVod else null
            val keepSeries = if (quiet) foundSeries else null
            var renames: LiveRenames? = null
            try {
            val login = com.olympus.iptv.playlist.ProviderAuth.check(saved)
            app.noteProviderLogin(saved.id, login)
            if (login == com.olympus.iptv.playlist.ProviderLoginState.INVALID) {
                withContext(Dispatchers.Main) {
                    if (!isDestroyed) showProviderLoginRejected()
                }
                return@launch
            }
            val rules = runCatching { app.playlistStore.lineup(saved.id) }.getOrNull()
            val stripFront = rules?.namePrefixes.orEmpty()
            val stripBack = rules?.nameSuffixes.orEmpty()
            val liveScope = if (rules?.includeInternational == true && saved.includeInternational != true) {
                saved.copy(includeInternational = true)
            } else {
                saved
            }
            if (saved.type == PlaylistType.XTREAM) {
                coroutineScope {
                    var liveAdded = 0
                    var liveFromCloud = false
                    var showAdded = 0
                    var showFromCloud = false
                    var movieAdded = 0
                    var movieFromCloud = false
                    suspend fun pullCloudLane(bucket: String) {
                        val cloud = com.olympus.iptv.playlist.CatalogIngest.syncBucket(app, saved, bucket)
                        if (cloud.state == com.olympus.iptv.playlist.CatalogIngest.CloudSyncState.UNAVAILABLE) {
                            val loader = com.olympus.iptv.playlist.PlaylistLoader()
                            when (bucket) {
                                CatalogDb.LIVE -> {
                                    val fresh = runCatching { loader.loadLive(saved) }.getOrNull()
                                    if (fresh != null && fresh.liveChannels.isNotEmpty()) {
                                        withContext(Dispatchers.IO) {
                                            db.insertMissing(saved.id, CatalogDb.LIVE, fresh.liveCategories, fresh.liveChannels)
                                        }
                                        liveFromCloud = true
                                        liveAdded += fresh.liveChannels.size
                                        reached = true
                                    } else {
                                        com.olympus.iptv.AppLog.info("Catalog", "Cloud live catalog was not ready; kept the saved channels")
                                    }
                                }
                                CatalogDb.SERIES -> {
                                    val fresh = runCatching { loader.loadShows(saved) }.getOrNull()
                                    val showChannels = fresh?.seriesChannels.orEmpty()
                                    if (showChannels.isNotEmpty()) {
                                        withContext(Dispatchers.IO) {
                                            db.insertMissing(saved.id, CatalogDb.SERIES, fresh?.seriesCategories.orEmpty(), showChannels)
                                        }
                                        showFromCloud = true
                                        showAdded += showChannels.size
                                        reached = true
                                    } else {
                                        com.olympus.iptv.AppLog.info("Catalog", "Cloud shows catalog was not ready; kept the saved shows")
                                    }
                                }
                                else -> {
                                    val fresh = runCatching { loader.loadMovies(saved) }.getOrNull()
                                    if (fresh != null && fresh.vodChannels.isNotEmpty()) {
                                        withContext(Dispatchers.IO) {
                                            db.insertMissing(saved.id, CatalogDb.VOD, fresh.vodCategories, fresh.vodChannels)
                                        }
                                        movieFromCloud = true
                                        movieAdded += fresh.vodChannels.size
                                        reached = true
                                    } else {
                                        com.olympus.iptv.AppLog.info("Catalog", "Cloud movie catalog was not ready; kept the saved movies")
                                    }
                                }
                            }
                            return
                        }
                        when (bucket) {
                            CatalogDb.LIVE -> {
                                liveFromCloud = true
                                liveAdded += cloud.added
                                if (quiet) newLive.addAll(cloud.categories)
                                else if (cloud.categories.isNotEmpty()) {
                                    publishAdded(CatalogDb.Added(cloud.categories, emptyList()), CatalogDb.LIVE)
                                }
                            }
                            CatalogDb.SERIES -> {
                                showFromCloud = true
                                showAdded += cloud.added
                                if (quiet) newSeries.addAll(cloud.categories)
                                else if (cloud.categories.isNotEmpty()) {
                                    publishAdded(CatalogDb.Added(cloud.categories, emptyList()), CatalogDb.SERIES)
                                }
                            }
                            else -> {
                                movieFromCloud = true
                                movieAdded += cloud.added
                                if (quiet) newVod.addAll(cloud.categories)
                                else if (cloud.categories.isNotEmpty()) {
                                    publishAdded(CatalogDb.Added(cloud.categories, emptyList()), CatalogDb.VOD)
                                }
                            }
                        }
                    }
                    val lowRam = com.olympus.iptv.ui.DeviceForm.isLowRam(app)
                    if (lowRam) {
                        withContext(com.olympus.iptv.playlist.CatalogLanes.dispatcher(com.olympus.iptv.playlist.CatalogKind.LIVE)) {
                            pullCloudLane(CatalogDb.LIVE)
                        }
                        withContext(com.olympus.iptv.playlist.CatalogLanes.dispatcher(com.olympus.iptv.playlist.CatalogKind.SHOWS)) {
                            pullCloudLane(CatalogDb.SERIES)
                        }
                        withContext(com.olympus.iptv.playlist.CatalogLanes.dispatcher(com.olympus.iptv.playlist.CatalogKind.MOVIES)) {
                            pullCloudLane(CatalogDb.VOD)
                        }
                    } else {
                        val liveJob = async(com.olympus.iptv.playlist.CatalogLanes.dispatcher(com.olympus.iptv.playlist.CatalogKind.LIVE)) {
                            pullCloudLane(CatalogDb.LIVE)
                        }
                        val showJob = async(com.olympus.iptv.playlist.CatalogLanes.dispatcher(com.olympus.iptv.playlist.CatalogKind.SHOWS)) {
                            pullCloudLane(CatalogDb.SERIES)
                        }
                        val movieJob = async(com.olympus.iptv.playlist.CatalogLanes.dispatcher(com.olympus.iptv.playlist.CatalogKind.MOVIES)) {
                            pullCloudLane(CatalogDb.VOD)
                        }
                        liveJob.await()
                        showJob.await()
                        movieJob.await()
                    }
                    if (liveFromCloud) {
                        added += liveAdded
                        reached = true
                        withContext(Dispatchers.Main) {
                            if (!isDestroyed && section == GuideSection.TV &&
                                binding.contentColumn.visibility == View.VISIBLE
                            ) {
                                showChannels()
                            }
                        }
                    }
                    if (showFromCloud) {
                        added += showAdded
                        reached = true
                    }
                    if (movieFromCloud) {
                        added += movieAdded
                        reached = true
                    }
                }
            } else {
                val fresh = runCatching { CountryIndex.annotate(loader.load(saved)) }.getOrNull()
                if (fresh != null) {
                    reached = true
                    val book = LiveRenames(db.liveNames(saved.id), stripFront, stripBack)
                    renames = book
                    val liveKnown = book.stored.keys
                    val movieKnown = db.knownChannelIds(saved.id, CatalogDb.VOD)
                    val liveRows = fresh.liveChannels.filter { it.id !in liveKnown }
                    val movieRows = fresh.vodChannels.filter { it.id !in movieKnown }
                    renameBatch(db, saved.id, fresh.liveChannels, book)
                    val live = db.insertMissing(saved.id, CatalogDb.LIVE, fresh.liveCategories, liveRows)
                    val movies = db.insertMissing(saved.id, CatalogDb.VOD, fresh.vodCategories, movieRows)
                    added += live.channels.size + movies.channels.size
                    if (quiet) {
                        newLive.addAll(live.categories)
                        newVod.addAll(movies.categories)
                        foundLive.addAll(live.channels)
                        foundVod.addAll(movies.channels)
                    } else {
                        publishAdded(live, CatalogDb.LIVE)
                        publishAdded(movies, CatalogDb.VOD)
                    }
                }
            }
            if (reached) app.playlistStore.saveLastRefreshAt(saved.id, System.currentTimeMillis())
            settleRenames(saved.id, renames)
            val renamedLive = renames?.changed.orEmpty()
            withContext(Dispatchers.Main) {
                if (isDestroyed) return@withContext
                showRenamedLive(renamedLive, reload = quiet || binding.groupColumn.visibility != View.VISIBLE)
                if (quiet) {
                    absorbNewCategories(newLive, newVod, newSeries, foundLive, foundVod, foundSeries)
                    showRefreshStatus(
                        if (added == 0) getString(R.string.refresh_quiet_done)
                        else getString(R.string.refresh_quiet_added, added)
                    )
                    binding.groupsRefresh.isRefreshing = false
                    binding.channelRefresh.isRefreshing = false
                    return@withContext
                }
                moviesPending = false
                showsPending = false
                if (loaded?.liveCategories?.isNotEmpty() == true) showLoading(false)
                binding.groupsRefresh.isRefreshing = false
                binding.channelRefresh.isRefreshing = false
                binding.refreshLine.visibility = View.VISIBLE
                binding.refreshLine.text = if (added == 0) {
                    getString(R.string.refresh_current)
                } else {
                    getString(R.string.refresh_added, added)
                }
                tightenNavRail()
                if (loaded == null) {
                    showGuide()
                    binding.errorText.visibility = View.VISIBLE
                    binding.errorText.text = movieError ?: getString(R.string.error_load)
                } else if (binding.groupColumn.visibility == View.VISIBLE) {
                    render(restoreFocus = false)
                }
            }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                withContext(Dispatchers.Main) {
                    if (isDestroyed) return@withContext
                    binding.groupsRefresh.isRefreshing = false
                    binding.channelRefresh.isRefreshing = false
                    showRefreshStatus(getString(R.string.refresh_offline_hint))
                    Toast.makeText(
                        screen(),
                        R.string.refresh_offline_hint,
                        Toast.LENGTH_LONG
                    ).show()
                    if (!quiet) {
                        binding.refreshLine.visibility = View.VISIBLE
                        binding.refreshLine.text = getString(R.string.refresh_offline_hint)
                    }
                }
            } finally {
                Process.setThreadPriority(previous)
                app.endCatalogPull(coroutineContext[kotlinx.coroutines.Job]!!)
            }
        }
        app.holdCatalogPull(pull)
        pull.start()
    }

internal fun BrowseActivity.ensureRefreshLoop() {
        val app = application as OlympusIptvApp
        app.quietCatalogRefresh = {
            if (!isDestroyed) refreshPlaylist(quiet = true)
        }
        app.ensureCatalogRefreshLoop()
        refreshLoop = app.catalogRefreshLoop
    }

internal fun BrowseActivity.showVpnPane() {
        settingsReturnCard = panes.cardAdminVpn
        epgPrefetchJob?.cancel()
        binding.btnAdmin.isSelected = true
        binding.btnAbout.isSelected = false
        binding.tabLive.isSelected = false
        binding.tabVod.isSelected = false
        binding.tabShows.isSelected = false
        binding.groupColumn.visibility = View.GONE
        binding.contentDivider.visibility = View.GONE
        binding.contentColumn.visibility = View.GONE
        binding.programPane.visibility = View.GONE
        binding.blankPane.visibility = View.GONE
        panes.hideAllSettingPanes()
        panes.ensureVpn().root.visibility = View.VISIBLE
        hidePreviewChrome()
        vpnUi.onShow()
    }

internal fun BrowseActivity.showRefreshPane() {
        settingsReturnCard = panes.cardAdminRefresh
        epgPrefetchJob?.cancel()
        binding.btnAdmin.isSelected = true
        binding.btnAbout.isSelected = false
        binding.tabLive.isSelected = false
        binding.tabVod.isSelected = false
        binding.tabShows.isSelected = false
        binding.groupColumn.visibility = View.GONE
        binding.contentDivider.visibility = View.GONE
        binding.contentColumn.visibility = View.GONE
        binding.programPane.visibility = View.GONE
        binding.blankPane.visibility = View.GONE
        panes.hideAllSettingPanes()
        panes.ensureRefresh().root.visibility = View.VISIBLE
        hidePreviewChrome()
        showRefreshInterval(refreshMinutes)
        panes.refreshNowCard.post { panes.refreshNowCard.requestFocus() }
        val app = application as OlympusIptvApp
        lifecycleScope.launch {
            val minutes = withContext(Dispatchers.IO) { app.playlistStore.refreshIntervalMinutes() }
            refreshMinutes = minutes
            if (!isDestroyed && panes.isRefreshVisible()) showRefreshInterval(minutes)
        }
    }

internal fun BrowseActivity.showRefreshStatus(text: String) {
        if (!viewReady() || isDestroyed) return
        pendingRefreshStatus = text
        panes.refreshOrNull?.refreshStatus?.text = text
    }

internal fun BrowseActivity.showRefreshInterval(minutes: Int) {
        panes.refreshOrNull?.refreshIntervalValue?.text = getString(R.string.refresh_every, intervalLabel(minutes))
    }

internal fun BrowseActivity.cycleRefreshInterval() {
        val choices = PlaylistStore.REFRESH_INTERVALS
        val index = choices.indexOf(refreshMinutes).let { if (it < 0) 1 else it }
        val next = choices[(index + 1) % choices.size]
        refreshMinutes = next
        showRefreshInterval(next)
        val app = application as OlympusIptvApp
        app.appScope.launch { app.playlistStore.saveRefreshIntervalMinutes(next) }
    }

internal fun BrowseActivity.queueNewChannels(live: List<Channel>, vod: List<Channel>, series: List<Channel>) {
        if (live.isNotEmpty()) pendingLive.addAll(live)
        if (vod.isNotEmpty()) pendingVod.addAll(vod)
        if (series.isNotEmpty()) pendingSeries.addAll(series)
        deliverPendingChannels()
    }

internal fun BrowseActivity.deliverPendingChannels() {
        if (isDestroyed) return
        if (binding.groupColumn.visibility != View.VISIBLE) return
        val categoryId = selectedCategoryId ?: return
        if (categoryId == PlaylistLoader.FAVORITES_ID ||
            categoryId == PlaylistLoader.RECENT_ID ||
            categoryId == PlaylistLoader.CONTINUE_ID ||
            categoryId == PlaylistLoader.TOP_WATCHED_ID
        ) return
        val incoming = when (section) {
            GuideSection.TV -> {
                val rows = if (categoryId == PlaylistLoader.ALL_ID) {
                    pendingLive.toList()
                } else {
                    pendingLive.filter { it.categoryId == categoryId }
                }
                pendingLive.clear()
                rows
            }
            GuideSection.MOVIES -> {
                val rows = pendingVod.filter { it.categoryId == categoryId }
                pendingVod.clear()
                rows
            }
            GuideSection.SHOWS -> {
                val rows = pendingSeries.filter { it.categoryId == categoryId }
                pendingSeries.clear()
                rows
            }
        }
        if (incoming.isEmpty()) return
        val seen = visibleChannels.mapTo(HashSet()) { it.id }
        val named = prepareGroup(incoming.filter { it.id !in seen }, activeConfig)
        if (named.isEmpty()) return
        channelAdapter.append(named)
        visibleChannels.addAll(named)
        binding.errorText.visibility = View.GONE
        binding.libraryStatus.visibility = View.GONE
    }

internal fun BrowseActivity.flushGroupRefresh() {
        if (isDestroyed) return
        if (groupsNeedRefresh && source != null && binding.groupColumn.visibility == View.VISIBLE) {
            groupsNeedRefresh = false
            render(restoreFocus = false, reloadChannels = false)
        }
        if (binding.groupColumn.visibility == View.VISIBLE) deliverPendingChannels()
    }

internal fun BrowseActivity.onMovieCount(count: Int) {
        movieCount = count
        val now = SystemClock.uptimeMillis()
        if (now - lastMoviePost < 400 && count % 500 != 0) return
        lastMoviePost = now
        runOnUiThread { publishLibraryStatus() }
    }

internal fun BrowseActivity.onMoviePercent(percent: Int) {
        moviePercent = percent
        runOnUiThread { publishLibraryStatus() }
    }

internal fun BrowseActivity.onShowCount(count: Int) {
        showCount = count
        val now = SystemClock.uptimeMillis()
        if (now - lastShowPost < 400 && count % 500 != 0) return
        lastShowPost = now
        runOnUiThread { publishLibraryStatus() }
    }

internal fun BrowseActivity.onShowPercent(percent: Int) {
        showPercent = percent
        runOnUiThread { publishLibraryStatus() }
    }

internal fun BrowseActivity.publishLibraryStatus() {
        if (!viewReady() || isDestroyed) return
        binding.libraryStatusText.text = when (section) {
            GuideSection.MOVIES -> movieStatus()
            GuideSection.SHOWS -> showStatus()
            else -> movieStatus()
        }
    }

internal fun BrowseActivity.movieStatus(): String {
        val error = movieError
        if (loadingFromDb && moviesPending) return getString(R.string.loading_saved_movies)
        if (moviesPending && movieAttempt > 1 && movieCount == 0) {
            return getString(R.string.loading_movies_retry, movieAttempt, error.orEmpty())
        }
        if (!moviesPending && !error.isNullOrBlank() && movieCount == 0) {
            return getString(R.string.movies_failed, error)
        }
        val percent = moviePercent
        val count = countFormat.format(movieCount)
        return when {
            percent >= 0 && movieCount > 0 -> getString(R.string.loading_movies_percent, percent, count)
            movieCount > 0 -> getString(R.string.loading_movies, count)
            percent >= 0 -> getString(R.string.loading_movies_percent, percent, count)
            else -> getString(R.string.loading_movies_wait)
        }
    }

internal fun BrowseActivity.showStatus(): String {
        if (loadingFromDb && showsPending) return getString(R.string.loading_saved_shows)
        val percent = showPercent
        val count = countFormat.format(showCount)
        return when {
            percent >= 0 && showCount > 0 -> getString(R.string.loading_shows_percent, percent, count)
            showCount > 0 -> getString(R.string.loading_shows, count)
            percent >= 0 -> getString(R.string.loading_shows_percent, percent, count)
            else -> getString(R.string.loading_shows_wait)
        }
    }

internal fun BrowseActivity.showCatalog(fetched: LoadedPlaylist, config: LineupConfig, openGuide: Boolean) {
        if ((application as OlympusIptvApp).credentialsInvalid(playlist?.id)) {
            showProviderLoginRejected()
            return
        }
        source = fetched
        loaded = fetched
        activeConfig = config
        (application as OlympusIptvApp).guideSource = fetched
        val app = application as OlympusIptvApp
        if (fetched.liveChannels.isNotEmpty() && fetched.liveChannels.size <= 200) {
            app.guideChannels = fetched.liveChannels
        } else if (app.guideChannels.isEmpty() || fetched.liveChannels.isNotEmpty()) {
            app.guideChannels = emptyList()
        }
        com.olympus.iptv.portal.DashboardHost.clearGuideCache()
        publishGuide()
        app.appScope.launch(Dispatchers.IO) {
            delay(20_000L)
            app.catalogDb.maintainAfterRefresh()
        }
        if (epgRepo.useNameEpg(config.nameEpg == true)) {
            epgCache.clear()
            epgRecent.clear()
        }
        val savedId = playlist?.id
        if (!savedId.isNullOrBlank()) {
            val appJobs = application as OlympusIptvApp
            binding.root.post {
                if (isDestroyed) return@post

                if (touchPrimary) {
                    appJobs.appScope.launch {
                        delay(6_000L)
                        if (isDestroyed) return@launch
                        runCatching { appJobs.catalogDb.cleanGroupImages(savedId) }.let { }
                    }
                } else {
                    val warmDelay = 12_000L
                    appJobs.appScope.launch {
                        delay(warmDelay)
                        if (isDestroyed) return@launch
                        val stamp = runCatching { appJobs.catalogDb.libraryStamp(savedId) }.getOrNull() ?: 0L
                        val stampKey = stamp.toString()
                        val last = runCatching { appJobs.playlistStore.catalogStamp(savedId) }.getOrNull().orEmpty()
                        val catalogFresh = stamp > 0L && stampKey == last
                        if (!catalogFresh) {
                            runCatching { appJobs.catalogDb.cleanGroupImages(savedId) }.let { }
                            delay(750L)
                            if (isDestroyed) return@launch
                            runCatching { appJobs.catalogDb.warmDashboard(savedId) }.let { }
                            if (stamp > 0L) {
                                runCatching { appJobs.playlistStore.saveCatalogStamp(savedId, stampKey) }.let { }
                            }
                        }
                        delay(1_000L)
                        if (isDestroyed) return@launch
                        val cacheFile = java.io.File(appJobs.filesDir, "watchmode-week.json")
                        val needsFresh = !catalogFresh ||
                            com.olympus.iptv.playlist.Watchmode.needsRefresh(cacheFile) ||
                            appJobs.freshCards(savedId).isNullOrEmpty()
                        if (needsFresh) appJobs.warmFresh(savedId)
                    }
                }
            }
        }
        epgRepo.useXmltv(fetched.xmltvByChannel.orEmpty())
        playlist?.let { epgRepo.warmupXtreamGuide(it) }
        renderedSection = null
        val stayOnHome = !openGuide ||
            panes.isDeviceVisible() ||
            panes.isAboutVisible() ||
            panes.isAdminVisible() ||
            binding.blankPane.visibility == View.VISIBLE ||
            panes.isRefreshVisible() ||
            panes.isVpnVisible()
        if (binding.groupColumn.visibility == View.VISIBLE) {
            render(restoreFocus = landOnGroups)
            return
        }
        if (stayOnHome) {
            render(restoreFocus = false, reloadChannels = false)
            return
        }
        selectedCategoryId = PlaylistLoader.FAVORITES_ID
        section = GuideSection.TV
        kind = ContentKind.LIVE
        showGuide()
        binding.tabLive.isSelected = true
        binding.tabVod.isSelected = false
        binding.tabShows.isSelected = false
        armGroupFocus()
        render(restoreFocus = true)
        reloadRecent()
    }

internal fun BrowseActivity.indexChannels(channels: List<Channel>): Pair<Map<String, List<Channel>>, Map<String, Channel>> {
        val byCategory = HashMap<String, MutableList<Channel>>()
        val byId = HashMap<String, Channel>(channels.size)
        for (channel in channels) {
            byId[channel.id] = channel
            val key = channel.categoryId ?: channel.groupTitle ?: continue
            byCategory.getOrPut(key) { ArrayList() }.add(channel)
        }
        return byCategory to byId
    }

internal fun BrowseActivity.showDashboardAddress() {
        showDashboardUrl(LineupClient.peekDashboardUrl() ?: com.olympus.iptv.portal.DashboardHost.url())
        lifecycleScope.launch {
            val url = runCatching { LineupClient(screen()).dashboardAddress() }.getOrNull()
            if (url.isNullOrBlank() || isDestroyed) return@launch
            showDashboardUrl(url)
        }
    }

internal fun BrowseActivity.focusHomeContinue() {
        if (binding.homeContinue.visibility != View.VISIBLE) {
            landOnContinue = false
            focusGroups()
            return
        }
        landOnContinue = false
        landOnGroups = false
        binding.homeContinuePlay.post {
            if (isDestroyed || binding.homeContinue.visibility != View.VISIBLE) return@post
            if (!binding.homeContinuePlay.requestFocus()) binding.homeContinue.requestFocus()
        }
    }

internal fun BrowseActivity.showDashboardUrl(url: String) {
        val clean = url.substringBefore('?')
        dashboardUrlText = clean
        panes.adminOrNull?.cardAdminWebDetail?.text = clean
        val urlValue = panes.deviceOrNull?.deviceUrlValue ?: return
        urlValue.text = clean
        urlValue.setTextColor(getColor(R.color.accent))
    }

internal fun BrowseActivity.removePlaylistAndRestart() {
        if (removingPlaylist) return
        removingPlaylist = true
        panes.deviceOrNull?.deviceRemovePlaylist?.isEnabled = false
        val density = resources.displayMetrics.density
        val pad = (28 * density).toInt()
        val spinner = ProgressBar(this).apply { isIndeterminate = true }
        val wrap = FrameLayout(this).apply {
            setPadding(pad, pad, pad, pad)
            addView(
                spinner,
                FrameLayout.LayoutParams((56 * density).toInt(), (56 * density).toInt(), Gravity.CENTER)
            )
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.device_removing_playlist)
            .setView(wrap)
            .setCancelable(false)
            .create()
        dialog.setOnShowListener {
            val app = application as OlympusIptvApp
            lifecycleScope.launch {
                val savedEmail = withContext(Dispatchers.IO) {
                    app.playlistStore.session.first()?.email.orEmpty()
                }
                val deviceId = withContext(Dispatchers.IO) { app.playlistStore.deviceId() }
                runCatching {
                    withContext(Dispatchers.IO) {
                        app.clearLocalPlaylist()
                    }
                }.onFailure { error ->
                    com.olympus.iptv.AppLog.error("Guide", "Remove playlist failed", error)
                }
                startActivity(
                    Intent(screen(), LoginActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                )
                finishNoAnim()
                app.appScope.launch {
                    runCatching { AppTunnel.disconnect(app) }.let { }
                    runCatching { app.stopService(Intent(app, RecordingService::class.java)) }.let { }
                    val cloudBase = com.olympus.iptv.BuildConfig.PORTAL_CLOUD_URL.trim().trimEnd('/')
                    if (cloudBase.startsWith("http") && savedEmail.isNotBlank() && deviceId.isNotBlank()) {
                        runCatching {
                            val token = com.olympus.iptv.playlist.LineupClient(app).ensureDeviceToken(savedEmail, deviceId)
                            val json = com.olympus.iptv.data.AppJson.gson.toJson(mapOf("email" to savedEmail, "deviceId" to deviceId))
                            val mediaType = okhttp3.MediaType.Companion.run { "application/json; charset=utf-8".toMediaType() }
                            val reqBody = okhttp3.RequestBody.Companion.run { json.toRequestBody(mediaType) }
                            val builder = okhttp3.Request.Builder()
                                .url("$cloudBase/api/playlist/remove")
                                .post(reqBody)
                                .header("X-Device-Id", deviceId)
                            if (!token.isNullOrBlank()) builder.header("X-Device-Token", token)
                            val apiKey = com.olympus.iptv.BuildConfig.PORTAL_API_KEY.trim()
                            if (apiKey.isNotEmpty()) builder.header("X-Olympus-Api-Key", apiKey)
                            com.olympus.iptv.playlist.HttpClients.shared.newCall(builder.build()).execute().close()
                        }.let { }
                    }
                }
            }
        }
        dialog.show()
    }

internal fun BrowseActivity.showBlank() {
        epgPrefetchJob?.cancel()
        binding.tabLive.isSelected = false
        binding.tabVod.isSelected = false
        binding.tabShows.isSelected = false
        binding.btnAdmin.isSelected = false
        binding.btnAbout.isSelected = false
        binding.groupColumn.visibility = View.GONE
        binding.contentDivider.visibility = View.GONE
        binding.contentColumn.visibility = View.GONE
        binding.programPane.visibility = View.GONE
        panes.hideAllSettingPanes()
        binding.blankPane.visibility = View.VISIBLE
        hidePreviewChrome()
        updateGroupClock()
        paintWelcomeClock()
    }

internal fun BrowseActivity.paintLastGroupChip() {
        if (!viewReady()) return
        val id = lastGroupId
        val name = lastGroupName
        if (!touchPrimary || id.isNullOrBlank() || name.isNullOrBlank() ||
            id == PlaylistLoader.FAVORITES_ID ||
            binding.groupColumn.visibility != View.VISIBLE
        ) {
            binding.btnLastGroup.visibility = View.GONE
            return
        }
        binding.btnLastGroup.text = getString(R.string.last_group_chip, name)
        binding.btnLastGroup.visibility = View.VISIBLE
    }

internal fun BrowseActivity.openLastGroup() {
        val id = lastGroupId ?: return
        val category = categoryAdapter.categories().firstOrNull { it.id == id }
            ?: Category(id = id, name = lastGroupName.orEmpty())
        Haptics.tick(binding.btnLastGroup)
        selectCategory(category, immediate = true)
    }

internal fun BrowseActivity.showLetterJump() {
        LetterJump.show(this, visibleChannels) { index ->
            binding.channelList.scrollToPosition(index)
            binding.channelList.post {
                if (!isDestroyed) focusRowAt(binding.channelList, index, R.id.playTarget)
            }
        }
    }

internal fun BrowseActivity.paintNowPlayingBar() {
        if (!viewReady()) return
        val app = application as OlympusIptvApp
        val channel = app.lastPlayed
        val match = channel != null && !channel.streamUrl.isBlank() && app.lastPlayedPlaylistId == playlist?.id
        channelAdapter.setPlaying(if (match && channel.kind == ContentKind.LIVE) channel.id else null)
        val held = com.olympus.iptv.ui.player.HeldLive.player != null &&
            com.olympus.iptv.ui.player.HeldLive.playlistId == playlist?.id
        if (!touchPrimary || (!match && !held)) {
            binding.nowPlayingBar.visibility = View.GONE
            binding.nowPlayingPreview.player = null
            binding.nowPlayingPreview.visibility = View.GONE
            return
        }
        val shown = com.olympus.iptv.ui.player.HeldLive.channel ?: channel ?: return
        val cleanName = com.olympus.iptv.data.NameStrip.shown(shown.name, shown.groupTitle)
        val liveTitle = epgCache[shown.id]?.now?.title?.takeIf { !com.olympus.iptv.data.NameStrip.isPlaceholderEvent(it) }
        binding.nowPlayingLabel.text = if (shown.kind == ContentKind.LIVE) {
            if (held) getString(R.string.now_playing) else "Continue Watching Live"
        } else {
            getString(R.string.now_playing)
        }
        binding.nowPlayingTitle.text = if (!liveTitle.isNullOrBlank()) "$cleanName · $liveTitle" else cleanName
        if (held) {
            binding.nowPlayingPreview.visibility = View.VISIBLE
            binding.nowPlayingPreview.player = com.olympus.iptv.ui.player.HeldLive.player
        } else {
            binding.nowPlayingPreview.player = null
            binding.nowPlayingPreview.visibility = View.GONE
        }
        binding.nowPlayingBar.visibility = View.VISIBLE
    }

internal fun BrowseActivity.resumeNowPlaying() {
        val app = application as OlympusIptvApp
        val channel = com.olympus.iptv.ui.player.HeldLive.channel ?: app.lastPlayed ?: return
        if (app.lastPlayedPlaylistId != playlist?.id &&
            com.olympus.iptv.ui.player.HeldLive.playlistId != playlist?.id
        ) return
        Haptics.tick(binding.nowPlayingResume)
        binding.nowPlayingPreview.player = null
        play(channel, queueOverride = listOf(channel), zapMode = PlayerActivity.ZAP_LIST, rememberReturn = true)
    }

internal fun BrowseActivity.paintFreshCount() {
        if (!viewReady()) return
        binding.freshCount.visibility = android.view.View.GONE
    }

internal fun BrowseActivity.showVpnStatus(state: TunnelState) {
        val detail = when (state) {
            is TunnelState.Off -> getString(
                if (AppTunnel.usesStreamTunnel()) R.string.vpn_stream_detail else R.string.admin_vpn_detail
            )
            is TunnelState.Connecting -> getString(R.string.vpn_connecting)
            is TunnelState.On -> getString(R.string.vpn_connected, state.label)
            is TunnelState.Reconnecting -> getString(R.string.vpn_reconnecting, state.label)
            is TunnelState.Failed -> state.message
        }
        pendingVpnDetail = detail
        panes.adminOrNull?.let { admin ->
            admin.cardAdminVpnDetail.text = if (state is TunnelState.Off) {
                getString(R.string.settings_vpn_short)
            } else {
                detail
            }
            admin.cardAdminVpnStatus.text = if (state is TunnelState.Off || state is TunnelState.Failed) {
                getString(R.string.settings_disabled)
            } else {
                getString(R.string.settings_active)
            }
        }
        val chip = when (state) {
            is TunnelState.On -> getString(R.string.vpn_chip, state.label)
            is TunnelState.Reconnecting -> getString(R.string.vpn_chip_retry)
            else -> ""
        }
        binding.vpnChip.text = chip
        binding.vpnChip.visibility = if (chip.isEmpty()) View.GONE else View.VISIBLE
    }

internal fun BrowseActivity.restoreHeldChannel() {
        val id = holdChannelId ?: return
        val index = visibleChannels.indexOfFirst { it.id == id }
        if (index < 0) {
            holdChannelId = null
            return
        }
        holdChannelId = null
        binding.channelList.scrollToPosition(index)
        binding.channelList.post {
            if (isDestroyed) return@post
            if (guideMenu == GuideMenu.PROGRAMS) focusProgram(index, currentProgramColumn(index))
            else focusRowAt(binding.channelList, index, R.id.playTarget)
        }
    }

internal fun BrowseActivity.reloadRenamedGroups() {
        val saved = playlist ?: return
        val data = source ?: return
        val app = application as OlympusIptvApp
        lifecycleScope.launch {
            val update = withContext(Dispatchers.IO) {
                val stamp = app.catalogDb.libraryStamp(saved.id)
                if (stamp == seenLibraryStamp) return@withContext null
                stamp to app.catalogDb.categoryNames(saved.id)
            } ?: return@launch
            if (isDestroyed) return@launch
            seenLibraryStamp = update.first
            val names = update.second
            fun cats(bucket: String, list: List<com.olympus.iptv.data.Category>) = list.map { category ->
                val name = names["$bucket\u0000${category.id}"]
                if (name.isNullOrBlank() || name == category.name) category else category.copy(name = name)
            }
            fun chans(bucket: String, list: List<com.olympus.iptv.data.Channel>) = list.map { channel ->
                val id = channel.categoryId ?: return@map channel
                val name = names["$bucket\u0000$id"]
                if (name.isNullOrBlank() || name == channel.groupTitle) channel else channel.copy(groupTitle = name)
            }
            val next = data.copy(
                liveCategories = cats(com.olympus.iptv.playlist.CatalogDb.LIVE, data.liveCategories),
                liveChannels = chans(com.olympus.iptv.playlist.CatalogDb.LIVE, data.liveChannels),
                vodCategories = cats(com.olympus.iptv.playlist.CatalogDb.VOD, data.vodCategories),
                vodChannels = chans(com.olympus.iptv.playlist.CatalogDb.VOD, data.vodChannels),
                seriesCategories = data.seriesCategories?.let { cats(com.olympus.iptv.playlist.CatalogDb.SERIES, it) },
                seriesChannels = data.seriesChannels?.let { chans(com.olympus.iptv.playlist.CatalogDb.SERIES, it) }
            )
            if (next == data) return@launch
            source = next
            loaded = next
            app.guideSource = next
            liveByCategory = emptyMap()
            vodByCategory = emptyMap()
            seriesByCategory = emptyMap()
            groupedSection = null
            if (binding.groupColumn.visibility == View.VISIBLE) render(restoreFocus = false)
        }
    }

internal fun BrowseActivity.reloadRecent() {
        val saved = playlist ?: return
        val app = application as OlympusIptvApp
        lifecycleScope.launch {
            val next = withContext(Dispatchers.IO) { app.playlistStore.recent(saved.id) }
            val stamp = next.joinToString { "${it.channelId}:${it.positionMs}:${it.updatedAt}" }
            if (stamp == recentStamp) return@launch
            recentStamp = stamp
            recentEntries = next
            invalidateTopWatchedCache()
            warmFavoriteAndRecentEpg()
            if (source != null) {
                val groupsOpen = binding.groupColumn.visibility == View.VISIBLE
                val keepRecent = selectedCategoryId == PlaylistLoader.RECENT_ID ||
                    selectedCategoryId == PlaylistLoader.TOP_WATCHED_ID ||
                    selectedCategoryId == PlaylistLoader.CONTINUE_ID
                render(restoreFocus = false, reloadChannels = groupsOpen || keepRecent)
                if (keepRecent && binding.contentColumn.visibility == View.VISIBLE) showChannels()
            }
        }
    }

internal fun BrowseActivity.withRecent(rest: List<Category>): List<Category> {
        val recent = Category(PlaylistLoader.RECENT_ID, getString(R.string.recent_watched), kind)
        return listOf(recent) + withTopWatched(rest)
    }

internal fun BrowseActivity.hasContinue(sectionNow: GuideSection): Boolean {
        if (sectionNow == GuideSection.TV) return false
        val wanted = sectionKey(sectionNow)
        return recentEntries.any { entrySection(it) == wanted && it.canResume() }
    }

internal fun BrowseActivity.withContinue(rest: List<Category>): List<Category> = withRecent(rest)

internal fun BrowseActivity.reloadFavorites() {
        val saved = playlist ?: return
        val app = application as OlympusIptvApp
        lifecycleScope.launch {
            val ids = withContext(Dispatchers.IO) { app.playlistStore.favorites(saved.id) }
            com.olympus.iptv.playlist.HostWarmup.launch(app, saved.id, ids)
            if (ids == favoriteOrder) return@launch
            applyFavorites(ids)
            val onFavs = selectedCategoryId == PlaylistLoader.FAVORITES_ID &&
                binding.contentColumn.visibility == View.VISIBLE
            if (loaded != null && binding.groupColumn.visibility == View.VISIBLE) {
                render(restoreFocus = false, reloadChannels = onFavs)
            } else if (onFavs) {
                showChannels()
            }
        }
    }

internal fun BrowseActivity.favoriteMoveDirection(event: KeyEvent): Int? {
        val moved = event.isCtrlPressed || event.isAltPressed || event.isShiftPressed
        return when (event.keyCode) {
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> -1
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> 1
            KeyEvent.KEYCODE_DPAD_UP -> if (moved) -1 else null
            KeyEvent.KEYCODE_DPAD_DOWN -> if (moved) 1 else null
            else -> null
        }
    }

internal fun BrowseActivity.channelHasMore(): Boolean = !pageExhausted

internal fun BrowseActivity.channelStep(): Int {
        val grid = binding.channelList.layoutManager as? androidx.recyclerview.widget.GridLayoutManager
        return if (grid != null && section != GuideSection.TV) grid.spanCount else 1
    }

internal fun BrowseActivity.applyChannelLayout() {
        val phoneChrome = touchPrimary && com.olympus.iptv.ui.DeviceForm.isCompact(this)
        val titanRails = !phoneChrome && guideMenu == GuideMenu.CHANNELS
        val posters = section != GuideSection.TV
        if (channelAdapter.posterMode != posters) binding.channelList.recycledViewPool.clear()
        channelAdapter.plainRows = false
        channelAdapter.posterMode = posters
        binding.contentHint.visibility = if (posters) View.VISIBLE else View.GONE
        if (binding.contentHint.visibility == View.VISIBLE) {
            binding.contentHint.text = vodToolsLabel()
        }
        val manager = binding.channelList.layoutManager

        val density = resources.displayMetrics.density
        val measured = binding.channelList.width
        val availableDp = if (measured > 0 && density > 0f) {
            (measured / density).toInt()
        } else {
            val window = com.olympus.iptv.ui.DeviceForm.windowWidthDp(this)
            val rail = if (binding.groupColumn.visibility == View.VISIBLE) 230 else 48
            window - rail
        }
        val posterSpan = if (com.olympus.iptv.ui.DeviceForm.isTelevision(this)) {
            5
        } else {
            com.olympus.iptv.ui.DeviceForm.posterColumns(availableDp)
        }
        if (posters && manager !is androidx.recyclerview.widget.GridLayoutManager) {
            binding.channelList.layoutManager = androidx.recyclerview.widget.GridLayoutManager(this, posterSpan).apply {
                initialPrefetchItemCount = posterSpan * 2
            }
        } else if (posters && manager is androidx.recyclerview.widget.GridLayoutManager && manager.spanCount != posterSpan) {
            manager.spanCount = posterSpan
            manager.initialPrefetchItemCount = posterSpan * 2
        } else if (!posters && manager is androidx.recyclerview.widget.GridLayoutManager) {
            binding.channelList.layoutManager = LinearLayoutManager(this).apply {
                initialPrefetchItemCount = if (touchPrimary) 4 else 8
            }
        }
    }

internal fun BrowseActivity.wireHomeContinue() {
        binding.homeContinue.setOnClickListener {
            Haptics.tick(binding.homeContinue)
            openHomeContinue()
        }
        binding.homeContinuePlay.setOnClickListener {
            Haptics.tick(binding.homeContinuePlay)
            openHomeContinue()
        }
        binding.homeContinue.setOnLongClickListener {
            openContinueGroup()
            true
        }
        binding.homeContinuePlay.setOnLongClickListener {
            openContinueGroup()
            true
        }
        if (!touchPrimary) {
            binding.homeContinue.setOnFocusChangeListener { _, hasFocus ->
                FocusMotion.animate(binding.homeContinue, hasFocus)
            }
        }
        binding.homeContinue.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
                KeyEvent.KEYCODE_BUTTON_A -> {
                    openHomeContinue()
                    true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    binding.homeContinuePlay.requestFocus()
                    true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    focusGroups()
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (binding.shortcutRow.visibility == View.VISIBLE) {
                        binding.btnFavoritesSetup.requestFocus()
                        true
                    } else {
                        false
                    }
                }
                else -> false
            }
        }
        binding.homeContinuePlay.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
                KeyEvent.KEYCODE_BUTTON_A -> {
                    openHomeContinue()
                    true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    binding.homeContinue.requestFocus()
                    true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    focusGroups()
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (binding.shortcutRow.visibility == View.VISIBLE) {
                        binding.btnFavoritesSetup.requestFocus()
                        true
                    } else {
                        false
                    }
                }
                else -> false
            }
        }
    }

internal fun BrowseActivity.wireHomeContinueFocusChain() {
        val continueVisible = binding.homeContinue.visibility == View.VISIBLE
        val downId = if (GuideFeel.chipDownTarget(continueVisible) == "homeContinue") {
            R.id.homeContinue
        } else {
            R.id.categoryList
        }
        listOf(
            binding.btnFavoritesSetup,
            binding.btnQueue,
            binding.btnFresh,
            binding.btnRemind,
            binding.btnParental
        ).forEach { chip ->
            chip.nextFocusDownId = downId
        }
        if (!continueVisible) return
        binding.homeContinue.nextFocusDownId = R.id.categoryList
        binding.homeContinuePlay.nextFocusDownId = R.id.categoryList
        binding.homeContinue.nextFocusRightId = R.id.homeContinuePlay
        binding.homeContinuePlay.nextFocusLeftId = R.id.homeContinue
        if (binding.shortcutRow.visibility == View.VISIBLE) {
            binding.homeContinue.nextFocusUpId = R.id.btnFavoritesSetup
            binding.homeContinuePlay.nextFocusUpId = R.id.btnFavoritesSetup
        } else {
            binding.homeContinue.nextFocusUpId = View.NO_ID
            binding.homeContinuePlay.nextFocusUpId = View.NO_ID
        }
        if (touchPrimary) {
            binding.homeContinue.isFocusableInTouchMode = false
            binding.homeContinuePlay.isFocusableInTouchMode = false
        }
    }

internal fun BrowseActivity.paintHomeContinue() {
        if (!viewReady()) return
        val isVod = section == GuideSection.MOVIES || section == GuideSection.SHOWS
        val wanted = sectionKey(section)
        val spot = if (isVod) recentEntries.firstOrNull { entrySection(it) == wanted && it.canResume() } else null
        val savedId = playlist?.id
        if (section == GuideSection.TV) {
            binding.homeContinue.visibility = View.GONE
            binding.homeContinue.tag = null
            landOnContinue = false
            wireHomeContinueFocusChain()
            return
        }
        if (spot == null || savedId.isNullOrBlank() || spot.channelId.isNullOrBlank()) {
            binding.homeContinue.visibility = View.GONE
            binding.homeContinue.tag = null
            landOnContinue = false
            wireHomeContinueFocusChain()
            return
        }
        val channelId = spot.channelId
        lifecycleScope.launch {
            val channel = withContext(Dispatchers.IO) {
                val db = (application as OlympusIptvApp).catalogDb
                db.readChannel(savedId, libraryBucket(section), channelId)
                    ?: db.readChannel(savedId, CatalogDb.VOD, channelId)
                    ?: db.readChannel(savedId, CatalogDb.SERIES, channelId)
            }
            if (isDestroyed || channel == null || section == GuideSection.TV) {
                binding.homeContinue.visibility = View.GONE
                binding.homeContinue.tag = null
                wireHomeContinueFocusChain()
                return@launch
            }
            val clean = com.olympus.iptv.data.Titles.clean(channel.name)
            val posMin = ((spot.positionMs ?: 0L) / 60_000L).coerceAtLeast(1L)
            val durMin = ((spot.durationMs ?: 0L) / 60_000L).coerceAtLeast(posMin)
            val leftMin = (durMin - posMin).coerceAtLeast(1L)
            binding.homeContinueTitle.text = clean
            binding.homeContinueMeta.text = if (durMin > posMin) {
                "${leftMin}m remaining • ${channel.groupTitle.orEmpty()}"
            } else {
                "Resume at ${posMin}m • ${channel.groupTitle.orEmpty()}"
            }
            binding.homeContinue.tag = channel
            binding.homeContinue.visibility = View.VISIBLE
            wireHomeContinueFocusChain()
            if (GuideFeel.landOnContinueStrip(false, true) && landOnContinue) {
                focusHomeContinue()
            }
        }
    }

internal fun BrowseActivity.openHomeContinue() {
        val channel = binding.homeContinue.tag as? Channel ?: return
        when (section) {
            GuideSection.TV -> {
                selectedCategoryId = PlaylistLoader.RECENT_ID
                selectedCategoryName = getString(R.string.recent_watched)
                categoryAdapter.setSelected(PlaylistLoader.RECENT_ID)
                play(channel, queueOverride = listOf(channel), zapMode = PlayerActivity.ZAP_LIST)
            }
            GuideSection.MOVIES, GuideSection.SHOWS -> {
                selectedCategoryId = PlaylistLoader.CONTINUE_ID
                selectedCategoryName = getString(R.string.continue_group)
                categoryAdapter.setSelected(PlaylistLoader.CONTINUE_ID)
                play(channel)
            }
        }
    }

internal fun BrowseActivity.openContinueGroup() {
        when (section) {
            GuideSection.TV -> {
                val category = Category(PlaylistLoader.RECENT_ID, getString(R.string.recent_watched), kind)
                selectCategory(category, immediate = true)
            }
            GuideSection.MOVIES, GuideSection.SHOWS -> {
                if (!hasContinue(section)) return
                val category = Category(PlaylistLoader.CONTINUE_ID, getString(R.string.continue_group), kind)
                selectCategory(category, immediate = true)
            }
        }
    }

internal fun BrowseActivity.markChannelsReady() {
        if (!landOnOpened) return
        if (section == GuideSection.TV &&
            railBrowse() &&
            !touchPrimary &&
            visibleChannels.isNotEmpty() &&
            guideMenu != GuideMenu.PROGRAMS
        ) {
            enterAiringProgram()
        }
        channelsStamp = openStamp
        openFocusTries = 0
        focusOpenedGuide()
    }

internal fun BrowseActivity.titleFocusHeld(): Boolean {
        val focused = currentFocus ?: return false
        if (!focusIsIn(binding.channelList)) return false
        val row = binding.channelList.getChildAdapterPosition(
            binding.channelList.findContainingItemView(focused) ?: return false
        )
        return row == 0
    }

internal fun BrowseActivity.focusFirstTitle() {
        binding.channelList.post {
            if (!landOnOpened) return@post
            focusRowAt(binding.channelList, 0, R.id.playTarget)
            binding.channelList.post {
                if (titleFocusHeld()) {
                    landOnOpened = false
                    openFocusTries = 0
                } else {
                    retryOpenedFocus()
                }
            }
        }
    }

internal fun BrowseActivity.fitChannelColumn() {
        if (guideMenu != GuideMenu.CHANNELS && guideMenu != GuideMenu.PROGRAMS) return
        if (binding.programPane.visibility != View.VISIBLE) return
        val density = resources.displayMetrics.density
        val number = if (section == GuideSection.TV) (32f + 6f) * density else 0f
        val chrome = number + (6f + 6f + 18f + 8f + 8f) * density
        val parent = binding.guideRow.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val minGuideCol = ((if (touchPrimary) 150f else 220f) * density).toInt()
        val capped = GuideFeel.columnWidth(widestNamePx(), chrome, parent).coerceAtLeast(minGuideCol)
        val params = binding.contentColumn.layoutParams as LinearLayout.LayoutParams
        if (params.width != capped || params.weight != 0f) {
            params.width = capped
            params.weight = 0f
            binding.contentColumn.layoutParams = params
        }
        if (epgReady()) epgCtl.syncChannelOffset()
    }

internal fun BrowseActivity.focusChannelPane() {
        val manager = binding.channelList.layoutManager as? LinearLayoutManager
        val index = manager?.findFirstVisibleItemPosition()?.takeIf { it >= 0 } ?: 0
        focusRowAt(binding.channelList, index, R.id.playTarget)
    }

internal fun BrowseActivity.rowSelectKey(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
            keyCode == KeyEvent.KEYCODE_ENTER ||
            keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER ||
            keyCode == KeyEvent.KEYCODE_BUTTON_A

internal fun BrowseActivity.focusedChannelRow(): Int {
        val focused = currentFocus ?: return 0
        val position = binding.channelList.findContainingViewHolder(focused)?.bindingAdapterPosition ?: return 0
        return position.takeIf { it >= 0 } ?: 0
    }

internal fun BrowseActivity.revealPendingChannel() {
        val index = pendingChannelFocus
        if (index < 0) return
        val focusId = pendingChannelFocusId
        val guide = pendingGuideFocus
        pendingChannelFocus = -1
        pendingChannelFocusId = View.NO_ID
        pendingGuideFocus = false
        val count = channelAdapter.itemCount
        if (count == 0) return
        val row = if (index < count) index else count - 1
        if (guide && binding.programPane.visibility == View.VISIBLE) {
            focusProgram(row, currentProgramColumn(row))
        } else {
            focusRowAt(binding.channelList, row, focusId)
        }
    }

internal fun BrowseActivity.openFavoritesSetup() {
        val saved = playlist ?: return
        val ready = loaded != null && !moviesPending && !showsPending
        startActivity(
            Intent(this, com.olympus.iptv.ui.login.FavoritesSetupActivity::class.java)
                .putExtra(com.olympus.iptv.ui.login.FavoritesSetupActivity.EXTRA_PLAYLIST_ID, saved.id)
                .putExtra(com.olympus.iptv.ui.login.FavoritesSetupActivity.EXTRA_CATALOG_READY, ready)
                .putExtra(com.olympus.iptv.ui.login.FavoritesSetupActivity.EXTRA_FROM_GUIDE, true)
        )
    }

internal fun BrowseActivity.armGroupFocus() {
        landOnGroups = true
        groupFocusTries = 0
        focusGroupIndex = -1
        if (focusIsIn(binding.navRail)) currentFocus?.clearFocus()
    }

internal fun BrowseActivity.focusGroups() {
        if (landOnOpened && section == GuideSection.TV && !focusIsIn(binding.channelList)) return
        if (categoryAdapter.itemCount == 0) {
            if (landOnGroups) retryGroupFocus()
            return
        }
        val index = when {
            landOnGroups -> categoryAdapter.selectedPosition()
                .coerceIn(0, categoryAdapter.itemCount - 1)
            focusGroupIndex >= 0 -> focusGroupIndex
                .coerceIn(0, categoryAdapter.itemCount - 1)
                .also { focusGroupIndex = -1 }
            else -> categoryAdapter.selectedPosition()
                .coerceIn(0, categoryAdapter.itemCount - 1)
        }
        binding.categoryList.scrollToPosition(index)
        binding.categoryList.post {
            if (landOnOpened) return@post
            val target = binding.categoryList.findViewHolderForAdapterPosition(index)?.itemView
            if (target != null) {
                target.requestFocus()
                if (landOnGroups) {
                    focusHandler.post {
                        if (!landOnGroups) return@post
                        val held = binding.categoryList.findContainingItemView(currentFocus ?: return@post)
                        val pos = if (held == null) -1 else binding.categoryList.getChildAdapterPosition(held)
                        if (pos == index) {
                            landOnGroups = false
                            groupFocusTries = 0
                            focusGroupIndex = -1
                        } else {
                            retryGroupFocus()
                        }
                    }
                }
            } else if (landOnGroups) {
                retryGroupFocus()
            } else {
                binding.categoryList.post {
                    binding.categoryList.findViewHolderForAdapterPosition(index)?.itemView?.requestFocus()
                }
            }
        }
    }

internal fun BrowseActivity.retryGroupFocus() {
        if (!landOnGroups || groupFocusTries >= 40) {
            landOnGroups = false
            groupFocusTries = 0
            focusGroupIndex = -1
            return
        }
        groupFocusTries += 1
        focusHandler.postDelayed({ focusGroups() }, 40L)
    }

internal fun BrowseActivity.isLiveBadgeGroup(category: Category): Boolean {
        if (section != GuideSection.TV) return false
        val name = category.name
        return name.contains("espn", ignoreCase = true) ||
            name.contains("dazn", ignoreCase = true) ||
            name.contains("sport", ignoreCase = true) ||
            name.contains("event", ignoreCase = true)
    }

internal fun BrowseActivity.refreshGroupCounts() {
        val saved = playlist ?: return
        val bucket = when (section) {
            GuideSection.TV -> CatalogDb.LIVE
            GuideSection.MOVIES -> CatalogDb.VOD
            GuideSection.SHOWS -> if (source?.seriesCategories.isNullOrEmpty()) CatalogDb.VOD else CatalogDb.SERIES
        }
        val token = ++groupCountToken
        val app = application as OlympusIptvApp
        val hiddenChannels = activeConfig.hiddenChannels.orEmpty().toSet()
        val hiddenCountries = activeConfig.hiddenCountries.orEmpty().toSet()
        val includeInternational = activeConfig.includeInternational
        val now = System.currentTimeMillis()
        val minuteBucket = if (bucket == CatalogDb.LIVE) now / 180_000L else 0L
        lifecycleScope.launch {
            val stamp = withContext(Dispatchers.IO) { app.catalogDb.libraryStamp(saved.id) }
            if (token != groupCountToken || isDestroyed) return@launch
            val key = saved.id + "\u0000" + bucket + "\u0000" + stamp + "\u0000" + minuteBucket + "\u0000" +
                hiddenChannels.hashCode() + "\u0000" + hiddenCountries.hashCode() + "\u0000" + includeInternational
            val cached = groupCountCache[key]
            if (cached != null) {
                val changed = groupCounts != cached
                if (!changed) return@launch
                groupCounts = cached
                if (!categoryAdapter.textOnly) categoryAdapter.refreshDetails()
                if (hideEmptyGroups && emptyGroupsChanged(cached)) {
                    render(restoreFocus = false, reloadChannels = false)
                }
                return@launch
            }
            // The open group's channel page uses the same database. Let that page
            // paint before counting, the same way the list appears before the guide.
            var waited = 0
            while (pageLoading && waited < 160 && token == groupCountToken && !isDestroyed) {
                delay(25)
                waited += 1
            }
            if (token != groupCountToken || isDestroyed) return@launch
            val countStarted = SystemClock.elapsedRealtime()
            val counts = withContext(Dispatchers.IO) {
                if (bucket == CatalogDb.LIVE) {
                    app.catalogDb.liveGroupCounts(
                        saved.id,
                        hiddenChannels,
                        now,
                        hiddenCountries,
                        includeInternational
                    )
                } else {
                    app.catalogDb.categoryCounts(saved.id, bucket)
                }
            }
            val countMs = SystemClock.elapsedRealtime() - countStarted
            if (countMs >= 1_000L) {
                com.olympus.iptv.AppLog.info("Catalog", "${section.name} category counts took ${countMs}ms")
            }
            if (token != groupCountToken || isDestroyed) return@launch
            if (groupCountCache.size > 9) groupCountCache.clear()
            groupCountCache[key] = counts
            val changed = groupCounts != counts
            if (!changed) return@launch
            groupCounts = counts
            if (bucket == CatalogDb.LIVE) rememberGuideCounts(saved.id, counts)
            if (!categoryAdapter.textOnly) categoryAdapter.refreshDetails()
            if (hideEmptyGroups && emptyGroupsChanged(counts)) {
                render(restoreFocus = false, reloadChannels = false)
            }
        }
    }

internal fun BrowseActivity.emptyGroupsChanged(counts: Map<String, Int>): Boolean {
        val shown = categoryAdapter.categories()
        if (shown.isEmpty()) return true
        return shown.any { category ->
            category.id != PlaylistLoader.FAVORITES_ID &&
                category.id != PlaylistLoader.FRESH_ID &&
                category.id != PlaylistLoader.FRESH_MOVIES_ID &&
                category.id != PlaylistLoader.FRESH_SHOWS_ID &&
                category.id != PlaylistLoader.ALL_ID &&
                (counts[category.id] ?: 0) <= 0
        }
    }

internal fun BrowseActivity.noteOpenedCategories(count: Int) {
        val opened = sectionOpened ?: return
        if (section != opened || count <= 2) return
        val ms = SystemClock.elapsedRealtime() - sectionOpenedAt
        sectionOpened = null
        if (ms >= 1_000L) {
            com.olympus.iptv.AppLog.info("Catalog", "${opened.name} categories shown in ${ms}ms, groups=$count")
        }
    }

internal fun BrowseActivity.withFresh(categories: List<Category>): List<Category> = categories

internal fun BrowseActivity.freshBrowseCategories(): List<Category> = listOf(
        Category(PlaylistLoader.FRESH_MOVIES_ID, getString(R.string.fresh_movies), ContentKind.VOD),
        Category(PlaylistLoader.FRESH_SHOWS_ID, getString(R.string.fresh_shows), ContentKind.VOD)
    )

internal fun BrowseActivity.render(restoreFocus: Boolean = false, reloadChannels: Boolean = true) {
        if ((application as OlympusIptvApp).credentialsInvalid(playlist?.id)) {
            showProviderLoginRejected()
            return
        }
        val data = source ?: return
        if (railBrowse()) categoryAdapter.textOnly = true
        val favorites = Category(
            id = PlaylistLoader.FAVORITES_ID,
            name = getString(R.string.favorites),
            kind = kind
        )
        val config = activeConfig
        val categories = if (freshBrowse) {
            freshBrowseCategories()
        } else when (section) {
            GuideSection.TV -> {
                val listed = data.liveCategories.ifEmpty { heldLiveCategories }
                    .filter { it.id != PlaylistLoader.ALL_ID && !it.name.equals("All channels", ignoreCase = true) }
                    .filter { it.id == com.olympus.iptv.playlist.TwentyFourSeven.GROUP_ID || !com.olympus.iptv.playlist.TwentyFourSeven.mergesCategory(it.name) }
                if (data.liveCategories.isNotEmpty()) heldLiveCategories = listed
                val visible = LiveGroupOrder.distinctNames(withoutEmptyGroups(visibleGroups(listed, config)))
                val base = if (LiveGroupOrder.matches(config.groupOrder, visible)) {
                    visible
                } else {
                    LiveGroupOrder.arrange(visible)
                }
                val assembled = listOf(favorites) + base
                val adultTail = assembled.filter { it.id == com.olympus.iptv.playlist.AdultGroup.GROUP_ID }
                val ordered = if (adultTail.isEmpty()) assembled else assembled.filterNot { it.id == com.olympus.iptv.playlist.AdultGroup.GROUP_ID } + adultTail
                withFresh(ordered)
            }
            GuideSection.MOVIES -> withFresh(
                listOf(favorites) + withoutEmptyGroups(visibleGroups(data.vodCategories, config))
            )
            GuideSection.SHOWS -> {
                val shows = data.seriesCategories.orEmpty().ifEmpty {
                    data.vodCategories.filter { PlaylistLoader.isSeriesName(it.name) }
                }
                withFresh(listOf(favorites) + withoutEmptyGroups(visibleGroups(shows, config)))
            }
        }
        if (!freshBrowse &&
            section != GuideSection.TV &&
            selectedCategoryId == PlaylistLoader.FAVORITES_ID &&
            favoriteIds.isEmpty() &&
            categories.size > 1
        ) {
            selectedCategoryId = categories[1].id
        }
        if (selectedCategoryId == null || categories.none { it.id == selectedCategoryId }) {
            selectedCategoryId = categories.firstOrNull()?.id
        }
        categoryAdapter.submit(categories, selectedCategoryId)
        noteOpenedCategories(categories.size)
        if (section == GuideSection.TV && !categoryAdapter.textOnly) {
            binding.categoryList.post { warmGroupNow(categories) }
        }
        refreshGroupCounts()
        if (binding.groupPills.visibility == View.VISIBLE) syncGroupPills()
        paintHomeContinue()
        if (reloadChannels && binding.contentColumn.visibility == View.VISIBLE) showChannels()
        renderedSection = section
        if (restoreFocus) focusGroups()
    }

internal class ChannelPane(
    val categoryId: String?,
    val channels: List<Channel>,
    val scroll: Int,
    val cursor: CatalogDb.PageCursor?,
    val exhausted: Boolean
)

internal fun BrowseActivity.captureChannelPane() {
    if (!viewReady() || visibleChannels.isEmpty() || freshBrowse) return
    val layout = binding.channelList.layoutManager as? LinearLayoutManager
    val scroll = layout?.findFirstVisibleItemPosition()?.coerceAtLeast(0) ?: 0
    sectionPanes[section] = ChannelPane(
        selectedCategoryId,
        visibleChannels.toList(),
        scroll,
        pageCursor,
        pageExhausted
    )
}

internal fun BrowseActivity.restoreChannelPane(pane: ChannelPane) {
    pageCursor = pane.cursor
    pageExhausted = pane.exhausted
    pageLoading = false
    emptyPageSkips = 0
    binding.libraryStatus.visibility = View.GONE
    visibleChannels.clear()
    visibleChannels.addAll(pane.channels)
    channelAdapter.submit(
        pane.channels,
        groupLabel(pane.categoryId),
        sequentialNumbers = pane.categoryId == PlaylistLoader.FAVORITES_ID
    )
    scrollGuideTogether(pane.scroll)
    finishChannelPane(pane.channels)
    syncProgramGuide()
    markChannelsReady()
}

internal fun BrowseActivity.showChannels() {
        if ((application as OlympusIptvApp).credentialsInvalid(playlist?.id)) return
        val catalog = source ?: return
        val query = ++channelQuery
        val categoryId = selectedCategoryId
        val sectionNow = section
        val config = activeConfig
        channelJob?.cancel()
        val waiting = when (sectionNow) {
            GuideSection.MOVIES -> moviesPending && catalog.vodCategories.isEmpty()
            GuideSection.SHOWS -> showsPending && catalog.seriesCategories.isNullOrEmpty()
            GuideSection.TV -> false
        }
        if (waiting) {
            showChannelWait(if (sectionNow == GuideSection.SHOWS) showStatus() else movieStatus())
            return
        }
        if (freshBrowse ||
            categoryId == PlaylistLoader.FRESH_ID ||
            categoryId == PlaylistLoader.FRESH_MOVIES_ID ||
            categoryId == PlaylistLoader.FRESH_SHOWS_ID
        ) {
            showFreshPreview()
            return
        }
        if (categoryId == PlaylistLoader.FOR_YOU_ID) {
            binding.libraryStatus.visibility = View.GONE
            channelJob = lifecycleScope.launch {
                val channels = withContext(Dispatchers.IO) { forYouChannels(config) }
                if (!stillShowing(query, sectionNow, categoryId)) return@launch
                channels.firstOrNull()?.logoUrl?.let { glowFrom(it) }
                publishChannels(channels, scrollTop = true)
            }
            return
        }
        if (categoryId == PlaylistLoader.LIVE_EVENTS_ID) {
            binding.libraryStatus.visibility = View.GONE
            channelJob = lifecycleScope.launch {
                val channels = withContext(Dispatchers.IO) { liveEventsHubChannels(config) }
                if (!stillShowing(query, sectionNow, categoryId)) return@launch
                publishChannels(channels, scrollTop = true)
            }
            return
        }
        if (categoryId == PlaylistLoader.RECENT_ID ||
            categoryId == PlaylistLoader.CONTINUE_ID ||
            categoryId == PlaylistLoader.TOP_WATCHED_ID
        ) {

            binding.libraryStatus.visibility = View.GONE
            channelJob = lifecycleScope.launch {
                val channels = withContext(Dispatchers.IO) {
                    when (categoryId) {
                        PlaylistLoader.CONTINUE_ID -> continueChannels(sectionNow, config)
                        PlaylistLoader.TOP_WATCHED_ID -> topWatchedFavorites(sectionNow, config)
                        else -> recentChannels(sectionNow, config)
                    }
                }
                if (!stillShowing(query, sectionNow, categoryId)) return@launch
                publishChannels(channels, scrollTop = true)
            }
            return
        }
        if (categoryId == PlaylistLoader.FAVORITES_ID) {
            if (!favoritesLoaded) {
                showChannelWait(getString(R.string.favorites_setup_loading))
                return
            }
            binding.libraryStatus.visibility = View.GONE
            channelJob = lifecycleScope.launch {
                val app = application as OlympusIptvApp
                var channels = withContext(Dispatchers.IO) { libraryFavorites(sectionNow, config) }
                val refresh = app.catalogRefresh
                if (channels.isEmpty() && (refresh?.isActive == true || favoriteIds.isNotEmpty())) {
                    showChannelWait(getString(R.string.favorites_setup_loading))
                    if (refresh?.isActive == true) refresh.join()
                    if (!stillShowing(query, sectionNow, categoryId)) return@launch
                    channels = withContext(Dispatchers.IO) { libraryFavorites(sectionNow, config) }
                }
                if (!stillShowing(query, sectionNow, categoryId)) return@launch
                val savedId = playlist?.id
                if (sectionNow == GuideSection.TV && !savedId.isNullOrBlank() && channels.isNotEmpty()) {
                    val savedEpg = withContext(Dispatchers.IO) { readSavedEpg(savedId, channels) }
                    if (!stillShowing(query, sectionNow, categoryId)) return@launch
                    paintSavedEpg(savedEpg)
                }
                publishChannels(channels, scrollTop = true)
            }
            return
        }
        if (categoryId != null) {
            loadGroupPage(reset = true)
            return
        }
    }

internal fun BrowseActivity.stillShowing(query: Int, sectionNow: GuideSection, categoryId: String?): Boolean {
        val open = binding.groupColumn.visibility == View.VISIBLE ||
            binding.contentColumn.visibility == View.VISIBLE
        return query == channelQuery &&
            !isDestroyed &&
            open &&
            section == sectionNow &&
            selectedCategoryId == categoryId
    }

internal fun BrowseActivity.readSavedEpg(
        savedId: String,
        channels: List<Channel>
    ): List<Pair<String, com.olympus.iptv.data.EpgNowNext>> {
        if (savedId.isBlank() || channels.isEmpty()) return emptyList()
        val pending = channels.filter { channel ->
            channel.kind == ContentKind.LIVE &&
                channel.seriesId.isNullOrBlank() &&
                !hasReadyEpg(channel.id)
        }
        if (pending.isEmpty()) return emptyList()
        val db = (application as OlympusIptvApp).catalogDb
        val lookupIds = ArrayList<String>(pending.size * 2)
        for (channel in pending) lookupIds.addAll(epgRepo.guideKeys(channel))
        val nowMs = System.currentTimeMillis()
        val byKey = runCatching {
            db.readEpgForChannels(
                savedId,
                lookupIds,
                com.olympus.iptv.playlist.EpgPaint.fromMs(nowMs),
                com.olympus.iptv.playlist.EpgPaint.toMs(nowMs),
                titlesOnly = true
            )
        }.getOrDefault(emptyMap())
        val loaded = ArrayList<Pair<String, com.olympus.iptv.data.EpgNowNext>>(pending.size)
        for (channel in pending) {
            val programs = epgRepo.guideKeys(channel).firstNotNullOfOrNull { key ->
                byKey[key]?.takeIf { it.isNotEmpty() }
            } ?: continue
            val next = com.olympus.iptv.playlist.EpgUtils.nowNext(programs)
            if (next.hasReadyListing()) loaded.add(channel.id to next)
        }
        return loaded
    }

internal fun BrowseActivity.paintSavedEpg(rows: List<Pair<String, com.olympus.iptv.data.EpgNowNext>>) {
        if (rows.isEmpty()) return
        if ((application as OlympusIptvApp).credentialsInvalid(playlist?.id)) return
        for ((id, epg) in rows) rememberEpg(id, epg)
    }

internal fun BrowseActivity.fillCachedEpg(channels: List<Channel>, categoryId: String) {
        if ((application as OlympusIptvApp).credentialsInvalid(playlist?.id)) return
        if (channels.isEmpty() || section != GuideSection.TV) return
        val savedId = playlist?.id ?: return
        val pending = channels.filter { it.kind == ContentKind.LIVE && !hasReadyEpg(it.id) }
        if (pending.isEmpty()) return
        lifecycleScope.launch(Dispatchers.IO) {
            val loaded = readSavedEpg(savedId, pending)
            if (loaded.isEmpty()) return@launch
            withContext(Dispatchers.Main) {
                if ((application as OlympusIptvApp).credentialsInvalid(playlist?.id)) return@withContext
                if (isDestroyed || selectedCategoryId != categoryId) return@withContext
                paintSavedEpg(loaded)
                for ((id, _) in loaded) channelAdapter.notifyEpgChanged(id)
            }
        }
    }

internal fun BrowseActivity.showFreshPreview() {
        val saved = playlist ?: return
        val sectionNow = section
        val categoryNow = selectedCategoryId
        val query = channelQuery
        val app = application as OlympusIptvApp
        app.warmFresh(saved.id)
        binding.libraryStatus.visibility = View.GONE
        val bucket = when (categoryNow) {
            PlaylistLoader.FRESH_SHOWS_ID -> CatalogDb.SERIES
            PlaylistLoader.FRESH_MOVIES_ID -> CatalogDb.VOD
            else -> when (sectionNow) {
                GuideSection.SHOWS -> CatalogDb.SERIES
                GuideSection.MOVIES -> CatalogDb.VOD
                else -> CatalogDb.VOD
            }
        }
        if (visibleChannels.isEmpty() || categoryNow != lastFreshPaintId) {
            visibleChannels.clear()
            channelAdapter.submit(emptyList(), null)
            showChannelSkeleton(true)
        }
        channelJob?.cancel()
        channelJob = lifecycleScope.launch {
            suspend fun paint(cards: List<CatalogDb.FreshTitle>): Boolean {
                val loaded = withContext(Dispatchers.IO) {
                    val channels = freshChannels(saved.id, cards, bucket).let { rows ->
                        if (vodTitleFilter.isBlank()) rows
                        else rows.filter { it.name.contains(vodTitleFilter, ignoreCase = true) }
                    }
                    val movies = if (bucket == CatalogDb.VOD && cards.isNotEmpty()) {
                        cards.size
                    } else {
                        freshCardsFor(saved.id, CatalogDb.VOD).size
                    }
                    val shows = if (bucket == CatalogDb.SERIES && cards.isNotEmpty()) {
                        cards.size
                    } else {
                        freshCardsFor(saved.id, CatalogDb.SERIES).size
                    }
                    Triple(channels, movies, shows)
                }
                if (!stillShowing(query, sectionNow, categoryNow)) return false
                showChannelSkeleton(false)
                paintFreshCounts(loaded.second, loaded.third)
                if (loaded.first.isNotEmpty()) {
                    lastFreshPaintId = categoryNow
                    publishChannels(loaded.first, scrollTop = true)
                    return true
                }
                return false
            }
            val ready = withContext(Dispatchers.IO) { freshCardsFor(saved.id, bucket) }
            if (!stillShowing(query, sectionNow, categoryNow)) return@launch
            var painted = paint(ready)
            val job = app.freshJob
            if (job != null && job.isActive) job.join()
            if (!stillShowing(query, sectionNow, categoryNow)) return@launch
            val latest = withContext(Dispatchers.IO) { freshCardsFor(saved.id, bucket) }
            painted = paint(latest) || painted
            if (painted) return@launch
            showChannelWait(
                when (app.freshFailure) {
                    WatchmodeException.Kind.MISSING_KEY -> getString(R.string.fresh_need_key)
                    WatchmodeException.Kind.REJECTED -> getString(R.string.fresh_rejected)
                    WatchmodeException.Kind.FAILED -> getString(R.string.fresh_failed)
                    else -> getString(R.string.fresh_none_this_week)
                }
            )
        }
    }

internal fun BrowseActivity.freshCardsFor(playlistId: String, bucket: String): List<CatalogDb.FreshTitle> {
        val app = application as OlympusIptvApp
        val held = app.freshCards(playlistId).orEmpty()
        val matched = held.filter { it.bucket == bucket }
        if (matched.isNotEmpty()) return matched
        return app.catalogDb.recentLibraryTitles(playlistId).filter { it.bucket == bucket }
    }

internal fun BrowseActivity.vodToolsLabel(): String {
        if (freshBrowse) return getString(R.string.fresh_sort_hint)
        val sort = when (vodSort) {
            "za" -> getString(R.string.vod_sort_za)
            "newest" -> getString(R.string.vod_sort_newest)
            "year" -> getString(R.string.vod_sort_year)
            else -> getString(R.string.vod_sort_az)
        }
        return if (vodTitleFilter.isBlank()) sort else "$sort • $vodTitleFilter"
    }

internal fun BrowseActivity.openVodTools() {
        if (section == GuideSection.TV) return
        val labels = arrayOf(
            getString(R.string.vod_sort_az),
            getString(R.string.vod_sort_za),
            getString(R.string.vod_sort_newest),
            getString(R.string.vod_sort_year),
            getString(R.string.vod_filter),
            getString(R.string.vod_filter_clear)
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.vod_tools)
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> vodSort = "az"
                    1 -> vodSort = "za"
                    2 -> vodSort = "newest"
                    3 -> vodSort = "year"
                    4 -> {
                        val input = android.widget.EditText(this).apply {
                            hint = getString(R.string.vod_filter_hint)
                            setText(vodTitleFilter)
                            setSelection(text?.length ?: 0)
                        }
                        AlertDialog.Builder(this)
                            .setTitle(R.string.vod_filter)
                            .setView(input)
                            .setPositiveButton(android.R.string.ok) { _, _ ->
                                vodTitleFilter = input.text?.toString()?.trim().orEmpty()
                                applyChannelLayout()
                                showChannels()
                            }
                            .setNegativeButton(R.string.cancel, null)
                            .show()
                        return@setItems
                    }
                    5 -> vodTitleFilter = ""
                }
                applyChannelLayout()
                showChannels()
            }
            .show()
    }

internal fun BrowseActivity.paintFreshCounts(movies: Int, shows: Int) {
        val next = groupCounts.toMutableMap()
        if (movies > 0) next[PlaylistLoader.FRESH_MOVIES_ID] = movies
        if (shows > 0) next[PlaylistLoader.FRESH_SHOWS_ID] = shows
        if (next == groupCounts) return
        groupCounts = next
        if (!categoryAdapter.textOnly) categoryAdapter.refreshDetails()
    }

internal fun BrowseActivity.freshChannels(
        playlistId: String,
        cards: List<CatalogDb.FreshTitle>,
        bucket: String
    ): List<Channel> {
        if (cards.isEmpty()) return emptyList()
        val app = application as OlympusIptvApp
        val vodIds = ArrayList<String>()
        val seriesIds = ArrayList<String>()
        for (card in cards) {
            if (bucket.isNotEmpty() && card.bucket != bucket) continue
            if (card.bucket == CatalogDb.SERIES) seriesIds.add(card.id) else vodIds.add(card.id)
        }
        val vod = app.catalogDb.readChannelsByIds(playlistId, CatalogDb.VOD, vodIds).associateBy { it.id }
        val series = app.catalogDb.readChannelsByIds(playlistId, CatalogDb.SERIES, seriesIds).associateBy { it.id }
        val out = ArrayList<Channel>(cards.size)
        for (card in cards) {
            if (bucket.isNotEmpty() && card.bucket != bucket) continue
            val row = if (card.bucket == CatalogDb.SERIES) series[card.id] else vod[card.id]
            if (row != null) out.add(row)
        }
        return out
    }

internal fun BrowseActivity.showChannelWait(text: String) {
        pageCursor = null
        pageExhausted = false
        pageLoading = false
        visibleChannels.clear()
        channelAdapter.submit(emptyList(), null)
        binding.channelList.scrollToPosition(0)
        binding.libraryStatus.visibility = View.VISIBLE
        binding.libraryStatusText.text = text
        binding.errorText.visibility = View.GONE
        binding.programEmptyText.visibility = View.GONE
    }

internal fun BrowseActivity.publishChannels(channels: List<Channel>, scrollTop: Boolean) {
        pageCursor = null
        pageExhausted = true
        pageLoading = false
        val coldNames = ArrayList<String>()
        for (channel in channels) {
            if (!com.olympus.iptv.data.NameStrip.hasShown(channel.name)) coldNames.add(channel.name)
        }
        if (coldNames.isNotEmpty()) {
            (application as OlympusIptvApp).appScope.launch(kotlinx.coroutines.Dispatchers.Default) {
                com.olympus.iptv.data.NameStrip.prepare(coldNames)
            }
        }
        visibleChannels.clear()
        visibleChannels.addAll(channels)
        warmBrowseStreamHost(channels)
        val publishNs = System.nanoTime()
        channelAdapter.submit(
            channels,
            groupLabel(selectedCategoryId),
            sequentialNumbers = selectedCategoryId == PlaylistLoader.FAVORITES_ID
        )
        if (com.olympus.iptv.BuildConfig.DEBUG && channels.size >= 20) {
            val ms = (System.nanoTime() - publishNs) / 1_000_000L
            com.olympus.iptv.AppLog.info("Catalog", "Published ${section.name} ${channels.size} rows in ${ms}ms")
        }
        if (scrollTop) scrollGuideTogether(0)
        finishChannelPane(channels)
        syncProgramGuide()
        if (section == GuideSection.TV &&
            channels.isNotEmpty() &&
            binding.programPane.visibility == View.VISIBLE
        ) {
            binding.channelList.post { loadVisibleGuidePrograms() }
        }
        markChannelsReady()
        restoreHeldChannel()
        if (restorePlaybackFocus) {
            restorePlaybackFocus = false
            binding.channelList.post { restoreAfterPlayer() }
        }
    }

internal fun BrowseActivity.rememberGroupScroll() {
        val categoryId = selectedCategoryId ?: return
        val layout = binding.channelList.layoutManager as? LinearLayoutManager ?: return
        val first = layout.findFirstVisibleItemPosition()
        if (first >= 0) groupScrollOffset[categoryId] = first

        if (visibleChannels.size > 400) {
            visibleChannels.clear()
            channelAdapter.submit(emptyList(), null)
            pageCursor = null
            pageExhausted = false
        }
        paintNowPlayingBar()
        paintLastGroupChip()
    }

internal fun BrowseActivity.showChannelSkeleton(show: Boolean) {
        if (!viewReady()) return
        if (show) {
            if (binding.channelSkeleton.visibility != View.VISIBLE) {
                binding.channelSkeleton.visibility = View.VISIBLE
                binding.channelSkeleton.animate().cancel()
                binding.channelSkeleton.alpha = 0.45f
                val pulse = android.view.animation.AlphaAnimation(0.45f, 1.0f).apply {
                    duration = 750L
                    repeatMode = android.view.animation.Animation.REVERSE
                    repeatCount = android.view.animation.Animation.INFINITE
                }
                binding.channelSkeleton.startAnimation(pulse)
            }
            binding.libraryStatus.visibility = View.GONE
            binding.errorText.visibility = View.GONE
        } else {
            binding.channelSkeleton.clearAnimation()
            binding.channelSkeleton.alpha = 1f
            binding.channelSkeleton.visibility = View.GONE
        }
    }

internal fun BrowseActivity.maybePrefetchGroupPage(recyclerView: androidx.recyclerview.widget.RecyclerView) {
        if (pageExhausted || pageLoading) return
        val layout = recyclerView.layoutManager as? LinearLayoutManager ?: return
        val last = layout.findLastVisibleItemPosition()
        if (last == androidx.recyclerview.widget.RecyclerView.NO_POSITION) return
        val remain = pagePrefetchRemain(selectedCategoryId)
        if (last >= channelAdapter.itemCount - remain) loadGroupPage(reset = false)
    }

internal fun BrowseActivity.loadGroupPage(reset: Boolean) {
        val held = selectedCategoryId
        if (held == PlaylistLoader.FAVORITES_ID ||
            held == PlaylistLoader.RECENT_ID ||
            held == PlaylistLoader.CONTINUE_ID ||
            held == PlaylistLoader.TOP_WATCHED_ID ||
            held == PlaylistLoader.FOR_YOU_ID ||
            held == PlaylistLoader.LIVE_EVENTS_ID ||
            held == PlaylistLoader.FRESH_ID ||
            held == PlaylistLoader.FRESH_MOVIES_ID ||
            held == PlaylistLoader.FRESH_SHOWS_ID
        ) {
            pageExhausted = true
            pageLoading = false
            binding.libraryStatus.visibility = View.GONE
            return
        }
        if (reset) {
            pageCursor = null
            namePageCursor = null
            pageExhausted = false
            pageLoading = false

            binding.libraryStatus.visibility = View.GONE
            binding.errorText.visibility = View.GONE
            binding.programEmptyText.visibility = View.GONE
            if (visibleChannels.isEmpty()) {
                channelAdapter.submit(emptyList(), groupLabel(selectedCategoryId), sequentialNumbers = false)
                showChannelSkeleton(true)
            }
        }
        if (pageExhausted || pageLoading) return
        val saved = playlist ?: return
        val sectionNow = section
        val categoryId = selectedCategoryId ?: return
        pageLoading = true
        if (reset) emptyPageSkips = 0
        channelJob?.cancel()
        val query = channelQuery
        val config = activeConfig
        val cursor = pageCursor
        val already = if (cursor == null) emptySet() else visibleChannels.mapTo(HashSet()) { it.id }
        val bucket = libraryBucket(sectionNow)
        val hiddenChannels = config.hiddenChannels.orEmpty().toSet()
        val hiddenGroups = config.hiddenGroups.orEmpty().toSet()
        val hiddenCountries = config.hiddenCountries.orEmpty().toSet()
        val pageBucket = if (categoryId == PlaylistLoader.ALL_ID) CatalogDb.LIVE else bucket
        val pageCategory = if (categoryId == PlaylistLoader.ALL_ID) null else categoryId
        val pageLimit = pageSizeFor(categoryId)
        val groupName = selectedCategoryName.trim()
        channelJob = lifecycleScope.launch {
            try {
            val page = withContext(Dispatchers.IO) {
                val db = (application as OlympusIptvApp).catalogDb
                if (pageCategory != null) {

                    val keepEnded = com.olympus.iptv.playlist.LiveGroupOrder.isCatchup(groupName) ||
                        com.olympus.iptv.playlist.LiveGroupOrder.isCatchup(pageCategory)
                    var opened = db.readGroupPage(
                        saved.id,
                        pageBucket,
                        pageCategory,
                        pageLimit,
                        cursor,
                        hiddenChannels,
                        if (pageCategory == com.olympus.iptv.playlist.TwentyFourSeven.GROUP_ID) hiddenCountries else emptySet(),
                        if (pageCategory == com.olympus.iptv.playlist.TwentyFourSeven.GROUP_ID) config.includeInternational else true,
                        keepEnded,
                        vodTitleFilter,
                        if (sectionNow == GuideSection.TV) "az" else vodSort,
                        if (groupName.isNotBlank() && !groupName.equals(pageCategory, ignoreCase = true)) groupName else ""
                    )
                    if (already.isNotEmpty()) {
                        opened = opened.copy(channels = opened.channels.filter { it.id !in already })
                    }
                    opened
                } else {
                    db.readVisiblePage(
                        saved.id,
                        pageBucket,
                        null,
                        pageLimit,
                        cursor,
                        hiddenChannels,
                        hiddenGroups,
                        hiddenCountries,
                        config.includeInternational
                    )
                }
            }
            val named = withContext(Dispatchers.Default) { prepareGroup(page.channels, config) }
            if (!stillShowing(query, sectionNow, categoryId)) {
                pageLoading = false
                return@launch
            }
            if (sectionNow == GuideSection.TV && named.isNotEmpty()) {
                val savedEpg = withContext(Dispatchers.IO) { readSavedEpg(saved.id, named) }
                if (!stillShowing(query, sectionNow, categoryId)) {
                    pageLoading = false
                    return@launch
                }
                paintSavedEpg(savedEpg)
                if (binding.programPane.visibility == View.VISIBLE) {
                    binding.channelList.post { loadVisibleGuidePrograms() }
                }
            }
            if (page.cursor != null) pageCursor = page.cursor
            if (page.exhausted) pageExhausted = true
            pageLoading = false
            if (cursor == null) {
                if (named.isEmpty() && !page.exhausted) {

                    emptyPageSkips += 1
                    if (emptyPageSkips <= MAX_EMPTY_PAGE_SKIPS) {
                        binding.channelList.post { loadGroupPage(reset = false) }
                    } else {
                        pageExhausted = true
                        visibleChannels.clear()
                        showChannelSkeleton(false)
                        channelAdapter.submit(emptyList(), groupLabel(categoryId), sequentialNumbers = false)
                        finishChannelPane(emptyList())
                        markChannelsReady()
                    }
                    return@launch
                }
                visibleChannels.clear()
                visibleChannels.addAll(named)
                warmBrowseStreamHost(named)
                showChannelSkeleton(false)
                channelAdapter.deferPhoneExtras = touchPrimary && nameOnlyGuideGroup()
                channelAdapter.submit(named, groupLabel(categoryId), sequentialNumbers = false)
                if (channelAdapter.deferPhoneExtras) {
                    binding.channelList.post {
                        channelAdapter.deferPhoneExtras = false
                        val layout = binding.channelList.layoutManager as? LinearLayoutManager
                        val first = layout?.findFirstVisibleItemPosition() ?: 0
                        val last = layout?.findLastVisibleItemPosition() ?: named.lastIndex
                        channelAdapter.refreshLogos(first, last)
                        for (channel in named) channelAdapter.notifyEpgChanged(channel.id)
                    }
                }
                refreshUnhealthy()
                val restoreId = returnChannelId ?: holdChannelId
                val restoreRow = if (!restoreId.isNullOrBlank()) {
                    named.indexOfFirst { it.id == restoreId }
                } else {
                    -1
                }
                val remembered = groupScrollOffset[categoryId] ?: 0
                when {
                    restoreRow >= 0 -> scrollGuideTogether(restoreRow)
                    remembered in named.indices -> scrollGuideTogether(remembered)
                    else -> scrollGuideTogether(0)
                }
                finishChannelPane(named)
                markChannelsReady()
                binding.channelList.post {
                    maybePrefetchGroupPage(binding.channelList)
                    scheduleEpisodePrefetch()
                }
            } else if (named.isNotEmpty()) {
                if (visibleChannels.isEmpty()) {
                    visibleChannels.addAll(named)
                    showChannelSkeleton(false)
                    channelAdapter.submit(named, groupLabel(categoryId), sequentialNumbers = false)
                    scrollGuideTogether(0)
                    finishChannelPane(named)
                    markChannelsReady()
                } else {
                    val seen = visibleChannels.mapTo(HashSet()) { it.id }
                    val fresh = named.filter { it.id !in seen }
                    if (fresh.isNotEmpty()) {
                        channelAdapter.append(fresh)
                        visibleChannels.addAll(fresh)
                        scheduleEpisodePrefetch()
                    }
                }
                revealPendingChannel()
                binding.channelList.post { maybePrefetchGroupPage(binding.channelList) }
            }
            if (pageExhausted) deliverPendingChannels()

            if (named.isEmpty() && !pageExhausted) {
                emptyPageSkips += 1
                if (emptyPageSkips <= MAX_EMPTY_PAGE_SKIPS) {
                    binding.channelList.post { loadGroupPage(reset = false) }
                } else {
                    pageExhausted = true
                    if (visibleChannels.isEmpty()) {
                        showChannelSkeleton(false)
                        finishChannelPane(emptyList())
                    }
                    revealPendingChannel()
                }
            } else {
                emptyPageSkips = 0
                if (named.isEmpty()) {
                    if (visibleChannels.isEmpty() && pageExhausted) finishChannelPane(emptyList())
                    revealPendingChannel()
                }
            }
            if (sectionNow == GuideSection.TV &&
                named.isNotEmpty() &&
                binding.programPane.visibility != View.VISIBLE &&
                stillShowing(query, sectionNow, categoryId) &&
                named.any { it.kind == ContentKind.LIVE && !hasReadyEpg(it.id) }
            ) {
                fillCachedEpg(named.take(GuideLookahead.CACHED_FILL), categoryId)
            }
            if (section == GuideSection.TV && binding.programPane.visibility == View.VISIBLE) {
                syncProgramGuide()
            } else if (landOnOpened) {
                focusOpenedGuide()
            }
            if (cursor == null && named.isNotEmpty()) restoreHeldChannel()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                pageLoading = false
                throw cancelled
            } catch (error: Throwable) {
                pageLoading = false
                com.olympus.iptv.AppLog.error("Guide", "The channel list failed to load", error)
                if (!stillShowing(query, sectionNow, categoryId)) return@launch
                showChannelSkeleton(false)
                finishChannelPane(emptyList())
            }
        }
    }

internal fun BrowseActivity.finishChannelPane(channels: List<Channel>) {
        binding.libraryStatus.visibility = View.GONE
        showChannelSkeleton(false)
        if (channels.isEmpty()) {
            if (section == GuideSection.TV && selectedCategoryId != null && selectedCategoryId != PlaylistLoader.FAVORITES_ID) {
                groupCountCache.clear()
                refreshGroupCounts()
            }
            val favoritesEmpty = selectedCategoryId == PlaylistLoader.FAVORITES_ID
            val continueEmpty = selectedCategoryId == PlaylistLoader.CONTINUE_ID
            val message = when {
                section == GuideSection.MOVIES && !movieError.isNullOrBlank() && source?.vodChannels.isNullOrEmpty() ->
                    getString(R.string.movies_failed, movieError)
                section == GuideSection.SHOWS && !showError.isNullOrBlank() && source?.seriesChannels.isNullOrEmpty() ->
                    showError
                favoritesEmpty -> getString(R.string.empty_favorites_cta)
                continueEmpty -> getString(R.string.empty_continue_cta)
                else -> getString(R.string.no_channels)
            }
            val showInProgramPane = section == GuideSection.TV && binding.programPane.visibility == View.VISIBLE
            if (showInProgramPane) {
                binding.errorText.visibility = View.GONE
                binding.programNowLine.visibility = View.INVISIBLE
                binding.programEmptyText.text = message
                binding.programEmptyText.visibility = View.VISIBLE
                val params = binding.contentColumn.layoutParams as LinearLayout.LayoutParams
                val minCol = (180 * resources.displayMetrics.density).toInt()
                if (params.width < minCol) {
                    params.width = minCol
                    params.weight = 0f
                    binding.contentColumn.layoutParams = params
                }
            } else {
                binding.programEmptyText.visibility = View.GONE
                binding.errorText.visibility = View.VISIBLE
                binding.errorText.text = message
            }
            val emptyCta = touchPrimary && (favoritesEmpty || continueEmpty)
            val targetView = if (showInProgramPane) binding.programEmptyText else binding.errorText
            if (emptyCta) {
                targetView.setOnClickListener {
                    when {
                        favoritesEmpty -> openFavoritesSetup()
                        continueEmpty -> openSection(
                            if (section == GuideSection.SHOWS) GuideSection.SHOWS else GuideSection.MOVIES
                        )
                        else -> Unit
                    }
                }
            } else {
                targetView.setOnClickListener(null)
            }
            targetView.isClickable = emptyCta
            targetView.isFocusable = false
            targetView.isFocusableInTouchMode = false
        } else {
            binding.errorText.visibility = View.GONE
            binding.programEmptyText.visibility = View.GONE
            binding.errorText.setOnClickListener(null)
            binding.errorText.isClickable = false
            binding.errorText.isFocusable = false
            val guideOwnsListings = section == GuideSection.TV &&
                binding.programPane.visibility == View.VISIBLE
            if (!guideOwnsListings) schedulePrefetch(channels)
            scheduleEpisodePrefetch()
            showChannelDetail(channels.first())
        }
    }

internal fun BrowseActivity.groupLabel(categoryId: String?): String? {
        if (categoryId == null ||
            categoryId == PlaylistLoader.ALL_ID ||
            categoryId == PlaylistLoader.FAVORITES_ID
        ) {
            return null
        }
        return activeConfig.groupNames?.get(categoryId)
    }

internal fun BrowseActivity.moveFavorite(channel: Channel, direction: Int) {
        if (selectedCategoryId != PlaylistLoader.FAVORITES_ID) return
        val key = Favorites.storedKey(channel, favoriteOrder)
        if (!ListOrder.swap(favoriteOrder, key, direction)) return
        val savedId = playlist?.id ?: return
        val snapshot = favoriteOrder.toList()
        val app = application as OlympusIptvApp
        app.appScope.launch {
            val base = app.playlistStore.favoritesRevision(savedId)
            runCatching { app.playlistStore.replaceFavorites(savedId, snapshot) }.let { }
            pushFavorites(app, savedId, base)
        }
        val channels = sortByChannelNumber(Favorites.ordered(snapshot, idIndex(section), favoriteIds))
        publishChannels(channels, scrollTop = false)
        val index = channels.indexOfFirst { it.id == channel.id }
        if (index < 0) return
        binding.channelList.scrollToPosition(index)
        binding.channelList.post {
            binding.channelList.findViewHolderForAdapterPosition(index)?.itemView?.requestFocus()
        }
    }

internal fun BrowseActivity.ensureGroupCountries() {
        if (groupCountriesReady || groupCountriesQueued) return
        val id = playlist?.id ?: return
        groupCountriesQueued = true
        binding.categoryList.post {
            if (isDestroyed || groupCountriesReady) return@post
            groupCountriesReady = true
            val app = application as OlympusIptvApp
            lifecycleScope.launch {
                val map = withContext(Dispatchers.IO) {
                    app.catalogDb.liveCountryByCategory(id)
                }
                if (isDestroyed) return@launch
                groupCountries = map
                groupCountriesLoaded = true
                groupedSection = null
                if (binding.groupColumn.visibility == View.VISIBLE && loaded != null) {
                    render(restoreFocus = false, reloadChannels = false)
                }
            }
        }
    }

internal fun BrowseActivity.selectCategory(category: Category, immediate: Boolean) {
        if (category.id == PlaylistLoader.FRESH_ID ||
            category.id == PlaylistLoader.FRESH_MOVIES_ID ||
            category.id == PlaylistLoader.FRESH_SHOWS_ID
        ) {
            categoryLoad?.let { focusHandler.removeCallbacks(it) }
            categoryLoad = null
            freshBrowse = true
            val shows = category.id == PlaylistLoader.FRESH_SHOWS_ID
            section = if (shows) GuideSection.SHOWS else GuideSection.MOVIES
            kind = ContentKind.VOD
            applyChannelLayout()
            categoryAdapter.setSelected(category.id)
            selectedCategoryId = if (category.id == PlaylistLoader.FRESH_ID) {
                PlaylistLoader.FRESH_MOVIES_ID
            } else {
                category.id
            }
            selectedCategoryName = if (shows) getString(R.string.fresh_shows) else getString(R.string.fresh_movies)
            paintFreshNav()
            showChannels()
            if (immediate) {
                if (!railBrowse()) showMenu(GuideMenu.CHANNELS)
                openStamp += 1
                channelsStamp = -1
                landOnOpened = true
                openFocusTries = 0
                focusOpenedGuide()
            }
            return
        }
        categoryAdapter.setSelected(category.id)
        selectedCategoryName = category.name
        if (immediate || binding.contentTitle.visibility == View.VISIBLE) styleGuideHeader()
        if (binding.groupPills.visibility == View.VISIBLE) syncGroupPills()
        categoryLoad?.let { focusHandler.removeCallbacks(it) }
        categoryLoad = null
        if (!immediate) {
            if (railBrowse() &&
                guideMenu == GuideMenu.CHANNELS &&
                binding.contentColumn.visibility == View.VISIBLE &&
                category.id != selectedCategoryId &&
                !GroupLock.locked(activeConfig, category.id)
            ) {
                val picked = category
                val load = Runnable {
                    if (isDestroyed || selectedCategoryId == picked.id) return@Runnable
                    selectedCategoryId = picked.id
                    showChannels()
                }
                categoryLoad = load
                focusHandler.post(load)
            }
            return
        }
        if (GroupLock.locked(activeConfig, category.id)) {
            showGroupPin(category, open = true)
            return
        }
        selectedCategoryId = category.id
        if (category.id != PlaylistLoader.FAVORITES_ID &&
            category.id != PlaylistLoader.CONTINUE_ID &&
            category.id != PlaylistLoader.RECENT_ID &&
            category.id != PlaylistLoader.FOR_YOU_ID &&
            category.id != PlaylistLoader.TOP_WATCHED_ID &&
            category.id != PlaylistLoader.ALL_ID
        ) {
            lastGroupId = category.id
            lastGroupName = category.name
            paintLastGroupChip()
        }
        showChannels()
        when {
            railBrowse() && !touchPrimary && section == GuideSection.TV -> enterAiringProgram()
            touchPrimary && railBrowse() && section == GuideSection.TV -> openFullGuide()
            section != GuideSection.TV -> {
                if (!railBrowse()) showMenu(GuideMenu.CHANNELS)
                openStamp += 1
                channelsStamp = -1
                landOnOpened = true
                openFocusTries = 0
                focusOpenedGuide()
            }
            !(railBrowse() && binding.programPane.visibility == View.VISIBLE) -> openFullGuide()
        }
    }

internal fun BrowseActivity.scheduleEpisodePrefetch() {
        if (section != GuideSection.SHOWS) return
        binding.channelList.post {
            if (section != GuideSection.SHOWS) return@post
            val layout = binding.channelList.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager
                ?: return@post
            val first = layout.findFirstVisibleItemPosition()
            val last = layout.findLastVisibleItemPosition()
            if (first < 0 || last < first) return@post
            val end = (last + 24).coerceAtMost(visibleChannels.lastIndex)
            val ids = ArrayList<String>(end - first + 1)
            for (index in first..end) {
                val channel = visibleChannels.getOrNull(index) ?: continue
                if (channel.streamUrl.isNotBlank()) continue
                val seriesId = channel.seriesId?.takeIf { it.isNotBlank() } ?: continue
                ids.add(seriesId)
            }
            prefetchEpisodeLists(ids.distinct())
        }
    }

internal fun BrowseActivity.prefetchEpisodeLists(seriesIds: List<String>) {
        val saved = playlist ?: return
        if (seriesIds.isEmpty()) return
        if (seriesIds == episodePrefetchIds && episodePrefetchJob?.isActive == true) return
        episodePrefetchJob?.cancel()
        episodePrefetchIds = seriesIds
        episodePrefetchJob = lifecycleScope.launch {
            if (!isActive || section != GuideSection.SHOWS || playlist?.id != saved.id) return@launch
            val pending = withContext(Dispatchers.IO) {
                seriesIds.filter { !EpisodeCache.contains(filesDir, saved.id, it) }
            }
            if (pending.isEmpty() || !isActive) return@launch
            pending.chunked(8).forEach { batch ->
                if (!isActive || section != GuideSection.SHOWS || playlist?.id != saved.id) return@launch
                coroutineScope {
                    batch.map { seriesId ->
                        async(Dispatchers.IO) {
                            if (EpisodeCache.contains(filesDir, saved.id, seriesId)) return@async
                            val fresh = EpisodeSequence.fetch(saved, seriesId)
                            if (fresh.isNotEmpty()) EpisodeCache.store(filesDir, saved.id, seriesId, fresh)
                        }
                    }.awaitAll()
                }
            }
        }
    }

internal fun BrowseActivity.warmFavoriteAndRecentEpg() {
        val saved = playlist ?: return
        favoriteGuideJob?.cancel()
        favoriteGuideJob = lifecycleScope.launch(Dispatchers.IO) {
            val db = (application as OlympusIptvApp).catalogDb
            val ids = ArrayList<String>()
            val seen = HashSet<String>()
            for (key in favoriteIds) {
                val id = when {
                    key.startsWith("live:") -> key.removePrefix("live:")
                    ':' in key -> continue
                    else -> key
                }
                if (seen.add(id)) ids.add(id)
            }
            for (channel in db.readDispatcharrFavorites(saved.id)) {
                if (seen.add(channel.id)) ids.add(channel.id)
            }
            if (ids.isEmpty() || !isActive) return@launch
            val byId = db.readChannelsByIds(saved.id, CatalogDb.LIVE, ids).associateBy { it.id }
            val channels = ArrayList<Channel>(ids.size)
            for (id in ids) {
                val row = byId[id] ?: continue
                if (row.kind != ContentKind.LIVE || !row.seriesId.isNullOrBlank()) continue
                if (epgRepo.rememberedUpcoming(saved, row).isNullOrEmpty()) channels.add(row)
            }
            for (batch in channels.chunked(80)) {
                if (!isActive || isDestroyed) return@launch
                epgRepo.fillVisible(saved, batch)
            }
        }
        lifecycleScope.launch {
            favoriteGuideJob?.join()
            val open = playlist ?: return@launch
            if (isDestroyed) return@launch
            epgRepo.warmShelf(open)
        }
    }

internal fun BrowseActivity.schedulePrefetch(channels: List<Channel>) {
        epgPrefetchWait?.let { focusHandler.removeCallbacks(it) }
        val phoneLive = touchPrimary &&
            com.olympus.iptv.ui.DeviceForm.isCompact(this) &&
            section == GuideSection.TV
        val limit = GuideLookahead.scheduleCount(touchPrimary, phoneLive)
        val snapshot = channels.filter { it.kind == ContentKind.LIVE }.take(limit)
        if (snapshot.isEmpty()) return
        val query = channelQuery
        val run = Runnable {
            epgPrefetchWait = null
            if (query != channelQuery) return@Runnable
            prefetchEpg(snapshot)
        }
        epgPrefetchWait = run
        focusHandler.postDelayed(run, if (phoneLive) 0L else if (touchPrimary) 220L else FOCUS_SETTLE_MS)
    }

internal fun BrowseActivity.pushFavorites(app: OlympusIptvApp, playlistId: String, baseRevision: Long) {
        app.appScope.launch {
            val email = app.playlistStore.session.first()?.email?.trim().orEmpty()
            if (email.isBlank()) return@launch
            val ids = app.playlistStore.favorites(playlistId)
            val revision = app.playlistStore.favoritesRevision(playlistId)
            LineupClient(app).pushFavorites(email, app.playlistStore.deviceId(), ids, revision, baseRevision)
        }
    }

internal fun BrowseActivity.restoreAfterPlayer() {
        val channelReturn = PlayerActivity.takeChannelReturn()
        if (section == GuideSection.TV) {
            val menu = when {
                touchPrimary -> GuideMenu.CHANNELS
                channelReturn -> GuideMenu.CHANNELS
                returnOnProgram -> GuideMenu.PROGRAMS
                returnMenu == GuideMenu.CHANNELS || returnMenu == GuideMenu.PROGRAMS -> returnMenu
                else -> GuideMenu.PROGRAMS
            }
            if (guideMenu != menu) showMenu(menu)
            val row = visibleChannels.indexOfFirst { it.id == returnChannelId }.let { if (it < 0) 0 else it }
            if (menu == GuideMenu.PROGRAMS && !touchPrimary) focusCurrentProgram(row) else focusReturnChannel(row)
            return
        }
        if (guideMenu != GuideMenu.CHANNELS) showMenu(GuideMenu.CHANNELS)
        val row = visibleChannels.indexOfFirst { it.id == returnChannelId }
        focusReturnChannel(row)
    }

internal fun BrowseActivity.focusReturnChannel(row: Int) {
        if (row < 0) {
            focusChannelPane()
            return
        }
        val nudge = (12 * resources.displayMetrics.density).toInt()
        scrollGuideTogether(row, nudge)
        binding.channelList.post {
            if (isDestroyed) return@post
            focusRowAt(binding.channelList, row, R.id.playTarget)
            binding.channelList.post {
                if (!isDestroyed) {
                    lockGuideRows(force = true)
                    focusRowAt(binding.channelList, row, R.id.playTarget)
                }
            }
        }
    }

internal fun BrowseActivity.playContinue(channel: Channel) {
        val saved = playlist ?: return
        val seriesId = channel.seriesId ?: return
        if (openingPlayer) return
        openingPlayer = true
        val episodeId = channel.streamUrl.takeIf { it.isNotBlank() }?.let { channel.id }
            ?: recentEntries.firstOrNull { it.seriesId == seriesId && it.canResume() }?.channelId
        lifecycleScope.launch {
            val episodes = EpisodeSequence.load(filesDir, saved, seriesId, (application as OlympusIptvApp).appScope)
            val ordered = EpisodeSequence.ordered(episodes)
            val episode = ordered.firstOrNull { it.id == episodeId } ?: ordered.firstOrNull()
            if (episode == null || episode.streamUrl.isBlank()) {
                openingPlayer = false
                startActivity(EpisodesActivity.intent(screen(), saved.id, channel))
                return@launch
            }
            SeriesPlay.open(screen(), saved.id, ordered, episode)
        }
    }

internal fun BrowseActivity.playCatchup(channel: Channel, program: EpgProgram) {
        val saved = playlist ?: return
        if (openingPlayer) return
        lifecycleScope.launch {
            val hydrated = withContext(Dispatchers.IO) {
                val db = (application as OlympusIptvApp).catalogDb
                db.readChannel(saved.id, CatalogDb.LIVE, channel.id) ?: channel
            }
            val url = CatchupUrls.url(saved, hydrated, program)
            if (url.isNullOrBlank()) return@launch
            returnMenu = guideMenu
            returnChannelId = channel.id
            returnOnProgram = true
            stopPreview()
            val playback = channel.copy(
                streamUrl = url,
                kind = ContentKind.VOD,
                name = program.title.ifBlank { channel.name }
            )
            val app = application as OlympusIptvApp
            app.playbackQueue = listOf(playback)
            openingPlayer = true
            startActivity(
                PlayerActivity.intent(
                    screen(),
                    channel = playback,
                    channelMeta = getString(R.string.catchup_meta, channel.name),
                    channelNext = program.timeRangeLabel(),
                    startIndex = 0,
                    playlistId = saved.id,
                    zapMode = PlayerActivity.ZAP_LIST,
                    categoryId = selectedCategoryId
                )
            )
        }
    }

internal fun BrowseActivity.showVodDetailSheet(channel: Channel) {
        if (isDestroyed) return
        val saved = playlist ?: return
        val isSeries = !channel.seriesId.isNullOrBlank()
        val cleanTitle = com.olympus.iptv.data.Titles.clean(channel.name)
        val resume = resumeEntry(channel)
        val sheet = BottomSheetDialog(this)
        val density = resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(getColor(R.color.bg_elevated))
        }
        val titleView = TextView(this).apply {
            text = cleanTitle
            textSize = 20f
            setTextColor(getColor(R.color.text_primary))
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        val metaView = TextView(this).apply {
            text = channel.groupTitle.orEmpty()
            textSize = 13f
            setTextColor(getColor(R.color.accent))
            setPadding(0, (4 * density).toInt(), 0, (10 * density).toInt())
        }
        val overviewView = TextView(this).apply {
            text = "Loading synopsis & ratings…"
            textSize = 14f
            maxLines = 5
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(getColor(R.color.text_secondary))
            setPadding(0, 0, 0, (16 * density).toInt())
        }
        val playBtn = android.widget.Button(this).apply {
            text = when {
                isSeries -> "Browse Seasons & Episodes"
                resume != null && resume.canResume() -> "▶ Resume (${((resume.positionMs ?: 0L) / 60_000L).coerceAtLeast(1L)}m)"
                else -> "▶ Play Now"
            }
            setBackgroundResource(R.drawable.bg_button)
            setTextColor(getColor(R.color.bg))
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setOnClickListener {
                sheet.dismiss()
                if (isSeries) {
                    startActivity(EpisodesActivity.intent(this@showVodDetailSheet, saved.id, channel))
                } else {
                    playDirect(channel)
                }
            }
        }
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (10 * density).toInt(), 0, 0)
        }
        val favBtn = android.widget.Button(this).apply {
            val isFav = Favorites.matches(channel, favoriteIds)
            text = if (isFav) "★ Favorited" else "☆ Add to Favorites"
            setBackgroundResource(R.drawable.bg_button_secondary)
            setTextColor(getColor(R.color.text_primary))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (8 * density).toInt()
            }
            setOnClickListener {
                toggleGuideFavorite(channel)
                val nowFav = Favorites.matches(channel, favoriteIds)
                text = if (nowFav) "★ Favorited" else "☆ Add to Favorites"
            }
        }
        val trailerBtn = android.widget.Button(this).apply {
            text = "🎬 Watch Trailer"
            setBackgroundResource(R.drawable.bg_button_secondary)
            setTextColor(getColor(R.color.text_primary))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                sheet.dismiss()
                lifecycleScope.launch {
                    val trailer = withContext(Dispatchers.IO) { TitleRatings.trailerFor(cleanTitle, isSeries) }
                    if (trailer == null) {
                        Toast.makeText(this@showVodDetailSheet, R.string.trailer_missing, Toast.LENGTH_SHORT).show()
                    } else {
                        val web = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=${trailer.key}"))
                        runCatching { startActivity(web) }.let { }
                    }
                }
            }
        }
        row2.addView(favBtn)
        row2.addView(trailerBtn)
        box.addView(titleView)
        box.addView(metaView)
        box.addView(overviewView)
        box.addView(playBtn)
        box.addView(row2)
        sheet.setContentView(box)
        sheet.show()
        playBtn.requestFocus()
        lifecycleScope.launch {
            val bundle = withContext(Dispatchers.IO) {
                runCatching { TitleRatings.peek(cleanTitle, isSeries) ?: TitleRatings.loadScores(cleanTitle, isSeries) }.getOrNull()
            }
            if (!sheet.isShowing || isDestroyed) return@launch
            if (bundle == null) {
                overviewView.text = channel.groupTitle.orEmpty()
                return@launch
            }
            val score = bundle.scoreLine(3)
            if (score.isNotBlank()) metaView.text = listOf(score, channel.groupTitle.orEmpty()).filter { it.isNotBlank() }.joinToString("  •  ")
            overviewView.text = bundle.overview.ifBlank { channel.groupTitle.orEmpty() }
        }
    }

internal fun BrowseActivity.play(
        channel: Channel,
        queueOverride: List<Channel>? = null,
        zapMode: String? = null,
        rememberReturn: Boolean = true,
        enterPip: Boolean = false
    ) {
        if (queueOverride == null && !enterPip && (channel.kind == ContentKind.VOD || !channel.seriesId.isNullOrBlank())) {
            val savedId = playlist?.id.orEmpty()
            val isSeries = !channel.seriesId.isNullOrBlank()
            val targetId = if (isSeries) channel.seriesId else channel.id
            val bucket = if (isSeries) CatalogDb.SERIES else CatalogDb.VOD
            startActivity(
                MediaDetailActivity.intent(
                    this,
                    playlistId = savedId,
                    itemId = targetId,
                    bucket = bucket,
                    name = channel.name,
                    logoUrl = channel.logoUrl,
                    service = channel.groupTitle.orEmpty(),
                    season = channel.season ?: -1
                )
            )
            return
        }
        playDirect(channel, queueOverride, zapMode, rememberReturn, enterPip)
    }

internal fun BrowseActivity.warmBrowseStreamHost(channels: List<Channel>) {
        if (!com.olympus.iptv.BuildConfig.IS_MOBILE_BUILD) return
        if (section != GuideSection.TV) return
        val url = channels.firstOrNull { it.streamUrl.isNotBlank() }?.streamUrl ?: return
        com.olympus.iptv.playlist.HttpClients.warmStreamHosts(listOf(url))
    }

internal fun BrowseActivity.playDirect(
        channel: Channel,
        queueOverride: List<Channel>? = null,
        zapMode: String? = null,
        rememberReturn: Boolean = true,
        enterPip: Boolean = false
    ) {
        (application as OlympusIptvApp).beginTune()
        if (channel.streamUrl.isNotBlank()) {
            com.olympus.iptv.playlist.HttpClients.warmStreamHosts(listOf(channel.streamUrl))
        }
        if (guideReturnChannel != null) clearGuideReturn()
        if (rememberReturn) {
            returnMenu = guideMenu
            returnChannelId = channel.id
            returnOnProgram = section == GuideSection.TV &&
                (guideMenu == GuideMenu.PROGRAMS || focusIsIn(binding.programPane))
            rememberGroupScroll()
            selectedCategoryId?.let { groupScrollOffset[it] =
                visibleChannels.indexOfFirst { row -> row.id == channel.id }.coerceAtLeast(0)
            }
        }
        if (selectedCategoryId == PlaylistLoader.CONTINUE_ID && !channel.seriesId.isNullOrBlank()) {
            stopPreview()
            playContinue(channel)
            return
        }
        if (!channel.seriesId.isNullOrBlank() && channel.streamUrl.isBlank()) {
            stopPreview()
            val saved = playlist ?: return
            startActivity(EpisodesActivity.intent(this, saved.id, channel))
            return
        }
        handOffPreview(channel)
        val mode = zapMode ?: when (selectedCategoryId) {
            PlaylistLoader.ALL_ID -> PlayerActivity.ZAP_ALL
            PlaylistLoader.FAVORITES_ID,
            PlaylistLoader.TOP_WATCHED_ID,
            PlaylistLoader.RECENT_ID,
            PlaylistLoader.CONTINUE_ID -> PlayerActivity.ZAP_LIST
            else -> PlayerActivity.ZAP_GROUP
        }
        val sourceQueue = queueOverride ?: visibleChannels
        if (sourceQueue.isEmpty() && mode == PlayerActivity.ZAP_LIST) return
        if (openingPlayer) return
        if (!com.olympus.iptv.ui.player.HeldLive.matches(channel.id)) {
            binding.nowPlayingPreview.player = null
            com.olympus.iptv.ui.player.HeldLive.release()
        } else {
            binding.nowPlayingPreview.player = null
        }
        epgPrefetchJob?.cancel()
        detailJob?.cancel()
        val playback = if (mode == PlayerActivity.ZAP_LIST) sourceQueue else listOf(channel)
        val keepAddresses = playback.any { it.streamUrl.isNotBlank() }
        val epg = epgCache[channel.id]
        val app = application as OlympusIptvApp
        app.playbackQueue = if (keepAddresses) playback else playback.map { it.copy(streamUrl = "") }
        val startIndex = app.playbackQueue.indexOfFirst { it.id == channel.id }.coerceAtLeast(0)
        if (channel.kind == ContentKind.LIVE && channel.seriesId.isNullOrBlank()) {
            val saved = playlist
            val seed = channel
            (application as OlympusIptvApp).appScope.launch(Dispatchers.IO) {
                val ready = if (seed.streamUrl.isNotBlank()) {
                    seed
                } else {
                    saved?.id?.let { id ->
                        (application as OlympusIptvApp).catalogDb.readChannel(
                            id,
                            com.olympus.iptv.playlist.CatalogDb.LIVE,
                            seed.id
                        )
                    } ?: seed
                }
                val playable = com.olympus.iptv.playlist.LiveStreamUrl.playable(ready, saved)
                if (playable.isNotBlank()) {
                    com.olympus.iptv.playlist.LiveHop.prefetch(playable)
                }
            }
        }
        openingPlayer = true
        startActivity(
            PlayerActivity.intent(
                this,
                channel = channel,
                channelMeta = epg?.nowLine() ?: channel.groupTitle.orEmpty(),
                channelNext = epg?.nextLine().orEmpty(),
                startIndex = startIndex,
                playlistId = playlist?.id,
                zapMode = mode,
                categoryId = selectedCategoryId,
                enterPip = enterPip && touchPrimary
            )
        )
    }

internal fun BrowseActivity.showLoading(loading: Boolean) {
        val hasSavedGroups = categoryAdapter.itemCount > 0 ||
            source?.liveCategories?.isNotEmpty() == true ||
            heldLiveCategories.isNotEmpty()
        binding.loading.visibility = if (loading && !hasSavedGroups) View.VISIBLE else View.GONE
        val hideLists = (loading && !hasSavedGroups) ||
            (application as OlympusIptvApp).credentialsInvalid(playlist?.id)
        binding.categoryList.visibility = if (hideLists) View.INVISIBLE else View.VISIBLE
        binding.channelList.visibility = if (hideLists) View.INVISIBLE else View.VISIBLE
    }

internal fun BrowseActivity.pageSizeFor(categoryId: String?): Int {
        val count = groupCounts[categoryId] ?: 0
        return when {
            touchPrimary -> PAGE_SIZE_PHONE
            count >= LARGE_LIVE_GROUP -> PAGE_SIZE_HUGE
            else -> PAGE_SIZE_TV
        }
    }

internal fun BrowseActivity.pagePrefetchRemain(categoryId: String?): Int {
        val count = groupCounts[categoryId] ?: 0
        return if (count >= LARGE_LIVE_GROUP) HUGE_PREFETCH_REMAIN else DEFAULT_PREFETCH_REMAIN
    }

internal fun BrowseActivity.markPosterWatched(channel: Channel) {
    val savedId = playlist?.id ?: return
    val app = application as OlympusIptvApp
    lifecycleScope.launch(Dispatchers.IO) {
        app.catalogDb.markWatched(savedId, channel.id, channel.seriesId, channel.season)
    }
    Toast.makeText(this, "Marked watched", Toast.LENGTH_SHORT).show()
}
