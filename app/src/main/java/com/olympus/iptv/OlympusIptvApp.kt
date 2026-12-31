package com.olympus.iptv

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.view.View
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import okio.Path.Companion.toOkioPath
import com.olympus.iptv.data.Channel
import com.olympus.iptv.data.LineupConfig
import com.olympus.iptv.data.PlaylistStore
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.olympus.iptv.playlist.CatalogDb
import com.olympus.iptv.portal.DashboardHost
import com.olympus.iptv.playlist.EpgRepository
import com.olympus.iptv.playlist.LineupClient
import com.olympus.iptv.playlist.XmltvLoad
import com.olympus.iptv.playlist.LoadedPlaylist
import com.olympus.iptv.playlist.FreshPlayable
import com.olympus.iptv.playlist.Watchmode
import com.olympus.iptv.playlist.WatchmodeException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

class OlympusIptvApp : Application(), SingletonImageLoader.Factory {
    private val appErrors = CoroutineExceptionHandler { _, error ->
        AppLog.error("App", "Background work failed", error)
        if (error is OutOfMemoryError ||
            generateSequence(error.cause) { it.cause }.any { it is OutOfMemoryError }
        ) {
            runCatching { catalogDb.releaseSearchExport() }.let { }
            runCatching { com.olympus.iptv.portal.DashboardHost.clearGuideCache() }.let { }
            guideChannels = emptyList()
            guideSource = null
            warmPlayer?.release()
            warmPlayer = null
            warmChannelId = null
            runCatching { System.gc() }.let { }
        }
    }
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + appErrors)
    @Volatile var catalogRefresh: Job? = null
    @Volatile var catalogPlaylistId: String? = null
    @Volatile var catalogLiveReady: CompletableDeferred<Boolean>? = null
    @Volatile var catalogPullHeld: Boolean = false
    @Volatile var catalogRefreshLoop: Job? = null
    @Volatile var quietCatalogRefresh: (() -> Unit)? = null
    private val catalogGate = Any()

    /** True when this call owns the single catalog pull. A second call waits outside. */
    fun beginCatalogPull(): Boolean = synchronized(catalogGate) {
        if (catalogPullHeld || catalogRefresh?.isActive == true) return false
        catalogPullHeld = true
        true
    }

    fun holdCatalogPull(job: Job) = synchronized(catalogGate) {
        catalogRefresh = job
    }

    fun endCatalogPull(job: Job) = synchronized(catalogGate) {
        if (catalogRefresh === job) catalogPullHeld = false
    }

    fun catalogPullActive(): Boolean = synchronized(catalogGate) {
        catalogPullHeld || catalogRefresh?.isActive == true
    }

    fun ensureCatalogRefreshLoop() {
        if (catalogRefreshLoop?.isActive == true) return
        catalogRefreshLoop = appScope.launch {
            while (isActive) {
                val saved = runCatching { playlistStore.session.first() }.getOrNull()
                if (saved == null) {
                    delay(15_000L)
                    continue
                }
                if (credentialsInvalid(saved.id)) {
                    delay(15_000L)
                    continue
                }
                if (playbackHoldsDevice()) {
                    delay(5_000L)
                    continue
                }
                val minutes = playlistStore.refreshIntervalMinutes().coerceAtLeast(1)
                val due = playlistStore.lastRefreshAt(saved.id) + minutes * 60_000L
                val wait = due - System.currentTimeMillis()
                if (wait > 0L) {
                    delay(wait.coerceAtMost(60_000L))
                    continue
                }
                if (catalogPullActive()) {
                    catalogRefresh?.join()
                    continue
                }
                val uiRefresh = quietCatalogRefresh
                if (uiRefresh != null) {
                    withContext(Dispatchers.Main) { uiRefresh() }
                    catalogRefresh?.join()
                } else {
                    runCatching { com.olympus.iptv.playlist.CatalogIngest.start(this@OlympusIptvApp, saved).await() }
                }
                if (playlistStore.lastRefreshAt(saved.id) + minutes * 60_000L <= System.currentTimeMillis()) {
                    delay(60_000L)
                }
            }
        }
    }

    suspend fun clearLocalPlaylist() {
        val running = catalogRefresh
        running?.cancel()
        withTimeoutOrNull(1_000L) { running?.join() }
        synchronized(catalogGate) {
            catalogPullHeld = false
            if (catalogRefresh === running) catalogRefresh = null
            catalogPlaylistId = null
        }
        playlistStore.resetDevice()
        catalogDb.wipeAll()
        stagedLineup = null
        guidePlaylistId = null
        guideSource = null
        guideChannels = emptyList()
        resetProviderLogin()
        com.olympus.iptv.portal.DashboardHost.clearGuideCache()
        appScope.launch {
            runCatching { com.olympus.iptv.remind.ReminderStore.clear(this@OlympusIptvApp) }
            runCatching { com.olympus.iptv.playlist.EpisodeCache.clear(filesDir) }
            runCatching { java.io.File(getExternalFilesDir(null), "recordings").deleteRecursively() }
            runCatching { java.io.File(filesDir, "watchmode-week.json").delete() }
            runCatching { java.io.File(filesDir, "fresh-cards.json").delete() }
            runCatching { java.io.File(filesDir, "guide-counts.txt").delete() }
            runCatching { java.io.File(filesDir, "guide-groups.txt").delete() }
            runCatching { java.io.File(filesDir, "catalogs").deleteRecursively() }
        }
    }

    @Volatile var autoResumeUsed = false

    lateinit var playlistStore: PlaylistStore
        private set

    val catalogDb: CatalogDb by lazy { CatalogDb(this) }
    val epgRepository = EpgRepository()

    var guidePlaylistId: String? = null
    var guideChannels: List<Channel> = emptyList()
    var playbackQueue: List<Channel> = emptyList()
    var guideSource: LoadedPlaylist? = null

    @Volatile var providerLoginState: com.olympus.iptv.playlist.ProviderLoginState =
        com.olympus.iptv.playlist.ProviderLoginState.UNKNOWN
    @Volatile var providerLoginPlaylistId: String? = null

    fun noteProviderLogin(playlistId: String, state: com.olympus.iptv.playlist.ProviderLoginState) {
        val samePlaylist = providerLoginPlaylistId == playlistId
        if (!samePlaylist) {
            providerLoginPlaylistId = playlistId
            providerLoginState = state
        } else if (state == com.olympus.iptv.playlist.ProviderLoginState.OK ||
            state == com.olympus.iptv.playlist.ProviderLoginState.INVALID
        ) {
            providerLoginState = state
        } else if (providerLoginState == com.olympus.iptv.playlist.ProviderLoginState.UNKNOWN) {
            providerLoginState = state
        }
        epgRepository.allowSavedGuide(
            providerLoginState != com.olympus.iptv.playlist.ProviderLoginState.INVALID
        )
    }

    fun resetProviderLogin() {
        providerLoginPlaylistId = null
        providerLoginState = com.olympus.iptv.playlist.ProviderLoginState.UNKNOWN
        epgRepository.allowSavedGuide(true)
    }

    fun credentialsInvalid(playlistId: String?): Boolean {
        if (providerLoginState != com.olympus.iptv.playlist.ProviderLoginState.INVALID) return false
        val current = providerLoginPlaylistId ?: return true
        return playlistId.isNullOrBlank() || playlistId == current
    }

    @Volatile var lastPlayed: Channel? = null
    @Volatile var lastPlayedPlaylistId: String? = null
    @Volatile var stagedLineup: Pair<String, LineupConfig>? = null
    private val lineupListeners = java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()

    fun watchLineup(listener: (String) -> Unit) {
        lineupListeners.add(listener)
    }

    fun unwatchLineup(listener: (String) -> Unit) {
        lineupListeners.remove(listener)
    }
    @Volatile var freshShown = false
    @Volatile var freshHold: FreshHold? = null
    @Volatile var freshJob: Job? = null
    @Volatile var freshFailure: WatchmodeException.Kind? = null

    data class FreshHold(
        val playlistId: String,
        val stamp: Long,
        val week: String,
        val cards: List<CatalogDb.FreshTitle>
    )

    fun freshCards(playlistId: String): List<CatalogDb.FreshTitle>? {
        val week = Watchmode.weekKey()
        freshHold?.takeIf { it.playlistId == playlistId && it.week == week }?.let { return it.cards }
        return readFreshFile(playlistId, week)?.also { freshHold = it }?.cards
    }

    fun warmFresh(playlistId: String) {
        if (playlistId.isBlank()) return
        if (playbackHoldsDevice()) return
        if (freshJob?.isActive == true) return
        freshJob = appScope.launch { prepareFresh(playlistId) }
    }

    private suspend fun prepareFresh(playlistId: String) {
        val cacheFile = File(filesDir, "watchmode-week.json")
        val week = Watchmode.weekKey()
        val stamp = runCatching { catalogDb.libraryStamp(playlistId) }.getOrDefault(0L)
        val held = freshHold
        if (held != null && held.playlistId == playlistId && held.week == week &&
            held.stamp == stamp && !Watchmode.needsRefresh(cacheFile) &&
            held.cards.none { staleFreshCard(it) }
        ) {
            return
        }
        val disk = readFreshFile(playlistId, week)
        if (disk != null && disk.stamp != stamp) {
            runCatching { catalogDb.clearFreshMissesForPlaylist(playlistId) }.let { }
        }
        if (disk != null && disk.stamp == stamp && !Watchmode.needsRefresh(cacheFile) &&
            disk.cards.none { staleFreshCard(it) }
        ) {
            freshHold = disk
            freshFailure = null
            return
        }
        if (disk != null) freshHold = disk
        if (BuildConfig.WATCHMODE_API_KEY.isBlank()) {
            val recent = runCatching { catalogDb.recentLibraryTitles(playlistId) }.getOrDefault(emptyList())
            if (recent.isNotEmpty()) {
                val next = FreshHold(playlistId, stamp, week, recent)
                freshHold = next
                freshFailure = null
                writeFreshFile(next)
            } else if (freshHold?.cards.isNullOrEmpty()) {
                freshFailure = WatchmodeException.Kind.MISSING_KEY
            }
            return
        }
        if (freshHold?.cards.isNullOrEmpty()) {
            val recent = runCatching { catalogDb.recentLibraryTitles(playlistId) }.getOrDefault(emptyList())
            if (recent.isNotEmpty()) {
                freshHold = FreshHold(playlistId, stamp, week, recent)
            }
        }
        try {
            val premieres = if (Watchmode.needsRefresh(cacheFile)) {
                Watchmode.refresh(cacheFile)
            } else {
                Watchmode.load(cacheFile)
            }
            val catalog = catalogDb.titlesForPremieres(playlistId, Watchmode.lookupPrefixes(premieres))
            val matched = if (catalog.isEmpty()) emptyList() else Watchmode.match(premieres, catalog)
            val preview = FreshHold(playlistId, stamp, week, matched)
            freshHold = preview
            freshFailure = null
            writeFreshFile(preview)
            val account = runCatching { playlistStore.account(playlistId) }.getOrNull()
            val cards = if (account == null || matched.isEmpty()) {
                matched
            } else {
                FreshPlayable.filter(filesDir, account, catalogDb, matched)
            }
            val next = FreshHold(
                playlistId,
                runCatching { catalogDb.libraryStamp(playlistId) }.getOrDefault(stamp),
                week,
                cards.ifEmpty { catalogDb.recentLibraryTitles(playlistId) }
            )
            freshHold = next
            freshFailure = null
            writeFreshFile(next)
        } catch (error: WatchmodeException) {
            val fallback = runCatching { catalogDb.recentLibraryTitles(playlistId) }.getOrDefault(emptyList())
            if (fallback.isNotEmpty()) {
                val next = FreshHold(playlistId, stamp, week, fallback)
                freshHold = next
                freshFailure = null
                writeFreshFile(next)
            } else {
                freshFailure = error.kind
            }
        } catch (error: OutOfMemoryError) {
            runCatching { catalogDb.releaseSearchExport() }.let { }
            runCatching { System.gc() }.let { }
            freshFailure = WatchmodeException.Kind.FAILED
        } catch (_: Exception) {
            freshFailure = WatchmodeException.Kind.FAILED
        }
    }

    private val freshGson get() = com.olympus.iptv.data.AppJson.gson

    private fun staleFreshCard(card: CatalogDb.FreshTitle): Boolean {
        val name = card.name.trim()
        return name.startsWith("18+") ||
            com.olympus.iptv.playlist.AdultGroup.isAdultGroup(name) ||
            com.olympus.iptv.playlist.AdultGroup.isAdultGroup(card.detail)
    }

    private fun readFreshFile(playlistId: String, week: String): FreshHold? {
        val file = File(filesDir, "fresh-cards.json")
        if (!file.exists()) return null
        val type = object : TypeToken<FreshHold>() {}.type
        val hold = runCatching { freshGson.fromJson<FreshHold>(file.readText(), type) }.getOrNull() ?: return null
        if (hold.playlistId != playlistId || hold.week != week) return null
        return hold
    }

    private fun writeFreshFile(hold: FreshHold) {
        runCatching { File(filesDir, "fresh-cards.json").writeText(freshGson.toJson(hold)) }.let { }
    }
    @Volatile var warmPlayer: androidx.media3.exoplayer.ExoPlayer? = null
    @Volatile var warmChannelId: String? = null
    @Volatile var fullScreenOwnsPlayback: Boolean = false
    @Volatile var previewOwnsPlayback: Boolean = false
    @Volatile var tuneWaitingForPicture: Boolean = false

    fun playbackHoldsDevice(): Boolean =
        fullScreenOwnsPlayback || previewOwnsPlayback || tuneWaitingForPicture

    fun beginTune() {
        tuneWaitingForPicture = true
    }

    fun pictureUp() {
        tuneWaitingForPicture = false
        com.olympus.iptv.vpn.AppTunnel.flushPendingStreamRoutes()
    }

    fun setPreviewPlayback(active: Boolean) {
        previewOwnsPlayback = active
        if (!active) com.olympus.iptv.vpn.AppTunnel.flushPendingStreamRoutes()
        if (!active) tuneWaitingForPicture = false
    }

    fun releasePlaybackHold() {
        if (playbackHoldsDevice()) return
        nudgeCloudSyncNow()
    }

    @Volatile private var warmed = false

    private val overscan = object : ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            if (activity is com.olympus.iptv.ui.player.PlayerActivity) return
            val content = activity.findViewById<View>(android.R.id.content) ?: return
            content.post { com.olympus.iptv.ui.InsetsPad.ensureOverscan(content) }
        }
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    fun warmAfterFirstFrame() {
        if (warmed) return
        warmed = true
        appScope.launch {
            runCatching { catalogDb.warmSearchIndex() }.let { }
            delay(12_000L)
            runCatching { com.olympus.iptv.playlist.TitleRatings.init(this@OlympusIptvApp, catalogDb) }.let { }
            runCatching { playlistStore.playerEngine() }.let { }
            runCatching { playlistStore.videoDecoder() }.let { }
            runCatching { catalogDb.catchUpEventWindows() }.let { }
        }
    }

    @Volatile private var cloudSyncJob: Job? = null
    @Volatile private var cloudSseActive = false
    @Volatile var lastSyncAt: Long = 0L
        private set
    @Volatile private var lastNudgeAt: Long = 0L
    private val activeActivities = java.util.concurrent.atomic.AtomicInteger(0)

    fun isCloudSseActive(): Boolean = cloudSseActive

    fun notifyLineupChanged(playlistId: String) {
        if (playlistId.isBlank()) return
        android.os.Handler(mainLooper).post {
            lineupListeners.forEach { listener -> listener(playlistId) }
        }
    }

    fun nudgeCloudSyncNow() {
        if (playbackHoldsDevice()) return
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastNudgeAt < 500L) return
        lastNudgeAt = now
        appScope.launch { runCatching { pullCloudChanges() }.let { } }
    }

    fun startCloudRealtimeSync() {
        cloudSyncJob?.cancel()
        cloudSyncJob = appScope.launch {
            var activeEmail = ""
            while (isActive) {
                val saved = runCatching { playlistStore.session.first() }.getOrNull()
                val email = saved?.email?.trim().orEmpty()
                if (saved != null && email.isNotBlank()) {
                    activeEmail = email
                    val deviceId = runCatching { playlistStore.deviceId() }.getOrDefault("")
                    if (deviceId.isNotBlank()) {
                        val client = com.olympus.iptv.playlist.LineupClient(this@OlympusIptvApp)
                        cloudSseActive = true
                        try {
                            val sseJob = client.subscribeSyncEvents(this, email, deviceId) { _ ->
                                if (!playbackHoldsDevice()) pullCloudChanges()
                            }
                            sseJob.join()
                        } finally {
                            cloudSseActive = false
                        }
                    }
                }
                delay(if (activeEmail.isBlank()) 4_000L else 2_000L)
            }
        }
    }

    @Volatile private var cloudLoginRevision = -1L
    @Volatile private var pushedLocalLogin = false
    private val cloudPull = Mutex()
    private val cloudStamps = HashMap<String, Long>()

    private fun watchCloudLogin() {
        appScope.launch {
            while (isActive) {
                val inForeground = activeActivities.get() > 0
                val playbackHold = playbackHoldsDevice()
                if (inForeground && !playbackHold) {
                    runCatching { pullCloudChanges() }.let { }
                }
                val loggedIn = runCatching { !playlistStore.session.first()?.email.isNullOrBlank() }.getOrDefault(false)
                if (loggedIn && com.olympus.iptv.BuildConfig.IS_MOBILE_BUILD) {
                    runCatching { com.olympus.iptv.vpn.AppTunnel.restore(this@OlympusIptvApp) }.let { }
                }
                val waitMs = when {
                    playbackHold -> 15_000L
                    !inForeground -> 60_000L
                    !loggedIn -> 2_500L
                    cloudSseActive -> 60_000L
                    else -> 4_000L
                }
                delay(waitMs)
            }
        }
    }

    private suspend fun pullCloudChanges() {
        cloudPull.withLock {
            val deviceId = runCatching { playlistStore.deviceId() }.getOrDefault("")
            if (deviceId.isBlank()) return
            val client = com.olympus.iptv.playlist.LineupClient(this)
            val stamp = client.pullSyncStamp(deviceId) ?: return
            lastSyncAt = System.currentTimeMillis()
            fun number(key: String): Long {
                val value = stamp.get(key) ?: return 0L
                if (value.isJsonNull || !value.isJsonPrimitive) return 0L
                return value.asLong
            }
            val loginRev = number("login")
            if (cloudStamps["login"] != loginRev) {
                if (loginRev == 0L || claimCloudLogin()) cloudStamps["login"] = loginRev
            }
            val saved = runCatching { playlistStore.session.first() }.getOrNull() ?: return
            val email = saved.email?.trim().orEmpty()
            if (email.isBlank()) return
            if (loginRev == 0L && !pushedLocalLogin) {
                val pushed = kotlinx.coroutines.withContext(Dispatchers.IO) {
                    client.pushProviderLogin(saved, deviceId, email)
                }
                if (pushed) {
                    pushedLocalLogin = true
                    cloudStamps.remove("login")
                }
            }
            val lineupRev = number("lineup")
            val prevLineupRev = cloudStamps["lineup"]
            if (prevLineupRev != lineupRev) {
                val local = playlistStore.lineup(saved.id)
                val remote = runCatching { client.remoteLineup(email, deviceId) }.getOrNull()
                if (remote != null) {
                    val cloudChanged = prevLineupRev != null && lineupRev != prevLineupRev
                    if (cloudChanged || (remote.revision ?: 0L) > (local.revision ?: 0L)) {
                        val baseApplied = if (cloudChanged && (remote.revision ?: 0L) <= (local.revision ?: 0L)) {
                            remote.copy(revision = maxOf(System.currentTimeMillis(), (local.revision ?: 0L) + 1L))
                        } else {
                            remote
                        }
                        val applied = com.olympus.iptv.playlist.AdultGroup.preserveLocalParentalOverrides(local, baseApplied)
                        playlistStore.saveLineup(saved.id, applied)
                        val prefixes = applied.namePrefixes.orEmpty()
                        val suffixes = applied.nameSuffixes.orEmpty()
                        if (prefixes != local.namePrefixes.orEmpty() || suffixes != local.nameSuffixes.orEmpty()) {
                            runCatching { catalogDb.rewriteNames(saved.id, prefixes, suffixes) }.let { }
                        }
                    }
                    cloudStamps["lineup"] = lineupRev
                }
            }
            val favoritesRev = number("favorites")
            val prevFavRev = cloudStamps["favorites"]
            if (prevFavRev != favoritesRev) {
                val localRev = playlistStore.favoritesRevision(saved.id)
                val remote = runCatching { client.pullFavorites(email, deviceId) }.getOrNull()
                if (remote != null) {
                    val cloudChanged = prevFavRev != null && favoritesRev != prevFavRev
                    if (cloudChanged || remote.second > localRev) {
                        playlistStore.saveFavorites(saved.id, remote.first, remote.second)
                    }
                    cloudStamps["favorites"] = favoritesRev
                }
            }
            val recordingsRev = number("recordings")
            val prevRecRev = cloudStamps["recordings"]
            if (prevRecRev != recordingsRev) {
                val localBook = playlistStore.recordingBook(saved.id)
                val remoteBook = runCatching { client.pullRecordings(email, deviceId) }.getOrNull()
                if (remoteBook != null) {
                    val cloudChanged = prevRecRev != null && recordingsRev != prevRecRev
                    if (cloudChanged || (remoteBook.revision ?: 0L) > (localBook.revision ?: 0L)) {
                        playlistStore.saveRecordingBook(saved.id, remoteBook)
                        com.olympus.iptv.record.RecordingService.start(this)
                    }
                    cloudStamps["recordings"] = recordingsRev
                }
            }
            val remindersRev = number("reminders")
            if (remindersRev == 0L && cloudStamps["reminders"] == null) {
                cloudStamps["reminders"] = 0L
            } else if (cloudStamps["reminders"] != remindersRev) {
                val remote = runCatching { client.fetchRemoteReminders(email, deviceId) }.getOrNull()
                if (remote != null) {
                    com.olympus.iptv.remind.applyCloudReminders(this, saved.id, remote)
                    cloudStamps["reminders"] = remindersRev
                }
            }
            val watchRev = number("watch")
            if (watchRev == 0L && cloudStamps["watch"] == null) {
                cloudStamps["watch"] = 0L
            } else if (cloudStamps["watch"] != watchRev) {
                val remoteWatch = runCatching { client.fetchWatchHistory(email, deviceId) }.getOrNull()
                if (remoteWatch != null) {
                    val localWatch = playlistStore.recent(saved.id)
                    for (entry in remoteWatch) {
                        val cid = entry.channelId?.takeIf { it.isNotBlank() } ?: continue
                        val localMatch = localWatch.firstOrNull { it.channelId == cid }
                        if (localMatch == null || (entry.updatedAt ?: 0L) > (localMatch.updatedAt ?: 0L)) {
                            playlistStore.rememberWatch(saved.id, entry)
                        }
                    }
                    cloudStamps["watch"] = watchRev
                }
            }
        }
    }

    private suspend fun claimCloudLogin(): Boolean {
        val deviceId = runCatching { playlistStore.deviceId() }.getOrDefault("")
        if (deviceId.isBlank()) return false
        val json = com.olympus.iptv.playlist.LineupClient(this).pullProviderLogin(deviceId) ?: return false
        val remote = com.olympus.iptv.playlist.CloudLogin.parse(json) ?: return false
        val existing = runCatching { playlistStore.session.first() }.getOrNull()
        if (com.olympus.iptv.playlist.CloudLogin.same(existing, remote)) {
            cloudLoginRevision = remote.revision
            return true
        }
        if (remote.revision > 0L && remote.revision == cloudLoginRevision) return true
        val saved = com.olympus.iptv.playlist.CloudLogin.apply(this, remote)
        cloudLoginRevision = remote.revision
        catalogRefresh?.cancel()
        com.olympus.iptv.playlist.CatalogIngest.start(this, saved)
        return true
    }

    override fun onCreate() {
        super.onCreate()
        com.olympus.iptv.playlist.HttpClients.install(this)
        if (BuildConfig.DEBUG) {
            android.os.StrictMode.setThreadPolicy(
                android.os.StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads()
                    .detectDiskWrites()
                    .penaltyLog()
                    .build()
            )
        }
        MemoryTrim.install(this)
        appScope.launch { com.olympus.iptv.data.AvSyncStore.warm(this@OlympusIptvApp) }
        appScope.launch { com.olympus.iptv.playlist.StreamHeaders.warm(this@OlympusIptvApp) }
        registerActivityLifecycleCallbacks(overscan)
        AppLog.install(this)
        playlistStore = PlaylistStore(this)
        appScope.launch(Dispatchers.IO) {
            runCatching { playlistStore.devicePrefs() }
        }
        appScope.launch(Dispatchers.IO) {
            val saved = runCatching { playlistStore.session.first() }.getOrNull() ?: return@launch
            val hasLibrary = runCatching { catalogDb.hasLibrary(saved.id) }.getOrDefault(false)
            if (!hasLibrary) {
                runCatching { com.olympus.iptv.playlist.CatalogIngest.start(this@OlympusIptvApp, saved) }
                    .onFailure { AppLog.error("Catalog", "Startup catalog pull failed", it) }
            }
            runCatching { com.olympus.iptv.playlist.CatalogIngest.repairSavedStreams(this@OlympusIptvApp, saved.id) }
                .onFailure { AppLog.error("Catalog", "Channel address repair failed", it) }
            com.olympus.iptv.playlist.DispatcharrLive.mapLoader = { playlist ->
                catalogDb.loadDispatcharrUuids(playlist.id)
            }
            com.olympus.iptv.playlist.DispatcharrLive.cloudWalk = { _, channel ->
                val email = runCatching {
                    kotlinx.coroutines.runBlocking { playlistStore.session.first() }
                }.getOrNull()?.email?.trim().orEmpty()
                val deviceId = kotlinx.coroutines.runBlocking { playlistStore.deviceId() }
                email.isNotBlank() &&
                    com.olympus.iptv.playlist.LineupClient(this@OlympusIptvApp)
                        .walkDispatcharrStream(email, deviceId, channel.id)
            }
            com.olympus.iptv.playlist.DispatcharrLive.ensure(saved)
            if (catalogDb.loadDispatcharrUuids(saved.id).isEmpty()) {
                runCatching {
                    com.olympus.iptv.playlist.CatalogIngest.pullDispatcharrUuids(this@OlympusIptvApp, saved)
                }.onFailure {
                    AppLog.error("Catalog", "Cloud UUID catalog pull failed", it)
                }
            }
        }
        android.os.Looper.myQueue().addIdleHandler {
            warmAfterFirstFrame()
            false
        }
        playlistStore.onLineupSaved = { id, config ->
            stagedLineup = id to config
            android.os.Handler(mainLooper).post {
                lineupListeners.forEach { listener -> listener(id) }
            }
        }
        playlistStore.onFavoritesSaved = { id ->
            android.os.Handler(mainLooper).post {
                lineupListeners.forEach { listener -> listener(id) }
            }
        }
        appScope.launch {
            com.olympus.iptv.remind.ReminderClock.start(this@OlympusIptvApp)
            com.olympus.iptv.playlist.CatalogSyncWorker.schedule(this@OlympusIptvApp)
            ensureCatalogRefreshLoop()
        }
        registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: android.app.Activity) {
                if (activity is com.olympus.iptv.remind.ReminderActivity) return
                com.olympus.iptv.remind.ReminderClock.arm(activity)
                nudgeCloudSyncNow()
            }

            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) = Unit
            override fun onActivityStarted(activity: android.app.Activity) {
                activeActivities.incrementAndGet()
            }
            override fun onActivityPaused(activity: android.app.Activity) = Unit
            override fun onActivityStopped(activity: android.app.Activity) {
                activeActivities.updateAndGet { (it - 1).coerceAtLeast(0) }
            }
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) = Unit
            override fun onActivityDestroyed(activity: android.app.Activity) = Unit
        })
        epgRepository.useLightGuide(com.olympus.iptv.ui.DeviceForm.lightDevice(this))
        epgRepository.attach(
            catalogDb,
            appScope,
            playbackHold = { playbackHoldsDevice() },
            fullScreenHold = { fullScreenOwnsPlayback },
            tuneHold = { tuneWaitingForPicture }
        ) {
            kotlinx.coroutines.withTimeoutOrNull(45_000L) { catalogLiveReady?.await() }
        }
        epgRepository.useCloudGuide { etag, channelIds, retainAll ->
            val email = playlistStore.session.first()?.email?.trim().orEmpty()
            val deviceId = playlistStore.deviceId()
            if (email.isBlank() || deviceId.isBlank()) {
                XmltvLoad()
            } else {
                val client = LineupClient(this)
                if (channelIds.size > 80) {
                    client.fetchCloudGuidePages(email, deviceId, channelIds) { playbackHoldsDevice() }
                } else {
                    while (playbackHoldsDevice()) {
                        kotlinx.coroutines.delay(400)
                    }
                    client.fetchCloudGuide(email, deviceId, etag, channelIds, retainAll)
                }
            }
        }
        startCloudRealtimeSync()
        watchCloudLogin()
        appScope.launch {
            DashboardHost.start(this@OlympusIptvApp)
            delay(45_000L)
            while (isActive) {
                runCatching { catalogDb.maintainDaily() }.let { }
                delay(6L * 60L * 60L * 1000L)
            }
        }
        com.olympus.iptv.playlist.HostRoute.attach(this)
        if (com.olympus.iptv.BuildConfig.IS_MOBILE_BUILD) {
            appScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                com.olympus.iptv.vpn.AppTunnel.restore(this@OlympusIptvApp)
            }
        } else {
            com.olympus.iptv.vpn.AppTunnel.restore(this)
        }
        val touch = com.olympus.iptv.ui.DeviceForm.isTouchPrimary(this)
        val lowRam = com.olympus.iptv.ui.DeviceForm.isLowRam(this)
        val highEndTv = com.olympus.iptv.ui.DeviceForm.isHighEndTv(this)
        com.olympus.iptv.ui.BackdropGlow.motion = !lowRam
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader {
        val lowRam = com.olympus.iptv.ui.DeviceForm.isLowRam(this)
        val highEndTv = com.olympus.iptv.ui.DeviceForm.isHighEndTv(this)
        val imageBytes = when {
            lowRam -> 16L * 1024 * 1024
            highEndTv -> 80L * 1024 * 1024
            else -> 64L * 1024 * 1024
        }
        val diskBytes = when {
            lowRam -> 20L * 1024 * 1024
            highEndTv -> 64L * 1024 * 1024
            else -> 48L * 1024 * 1024
        }
        return ImageLoader.Builder(this)
            .components {
                add(
                    OkHttpNetworkFetcherFactory(
                        callFactory = { com.olympus.iptv.playlist.HttpClients.shared }
                    )
                )
            }
            .crossfade(false)
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizeBytes(imageBytes)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("logos").toOkioPath())
                    .maxSizeBytes(diskBytes)
                    .build()
            }
            .build()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_COMPLETE) {
            runCatching { catalogDb.releaseMemory() }.let { }
            runCatching { com.olympus.iptv.portal.DashboardHost.clearGuideCache() }.let { }
            freshHold = null
            runCatching { SingletonImageLoader.get(this).memoryCache?.clear() }.let { }
        } else if (level >= TRIM_MEMORY_UI_HIDDEN) {
            runCatching { catalogDb.releaseMemory() }.let { }
            runCatching { com.olympus.iptv.portal.DashboardHost.clearGuideCache() }.let { }
            freshHold = null
            runCatching {
                SingletonImageLoader.get(this).memoryCache?.let { cache ->
                    cache.trimToSize(cache.maxSize / 2L)
                }
            }.let { }
        }
    }
}
