package com.olympus.iptv.playlist

import com.olympus.iptv.OlympusIptvApp
import com.olympus.iptv.data.Category
import com.olympus.iptv.data.Channel
import com.olympus.iptv.data.PlaylistType
import com.olympus.iptv.data.SavedPlaylist
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel as BatchChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

object CatalogIngest {
    class Progress {
        @Volatile var live: Int = 0
        @Volatile var movies: Int = 0
        @Volatile var shows: Int = 0

        fun overall(includeVod: Boolean): Int {
            val value = if (includeVod) (live + movies + shows) / 3 else live
            val capped = value.coerceIn(0, 100)
            if (capped >= 100) return 100
            return (capped / 5) * 5
        }
    }

    val progress = Progress()
    private val loader = PlaylistLoader()
    private val settled = HashSet<String>()
    private val reported = HashSet<String>()

    private fun report(message: String, error: Throwable? = null) {
        val key = message.take(180)
        val fresh = synchronized(reported) { reported.add(key) }
        if (!fresh) return
        com.olympus.iptv.AppLog.error("Catalog", message, error)
    }

    fun alreadySettled(playlistId: String): Boolean = synchronized(settled) { playlistId in settled }

    fun start(app: OlympusIptvApp, playlist: SavedPlaylist): CompletableDeferred<Boolean> {
        if (app.playbackHoldsDevice()) {
            val current = app.catalogLiveReady
            if (current != null && !current.isCompleted) return current
            return CompletableDeferred(true)
        }
        val running = app.catalogRefresh
        val ready = app.catalogLiveReady
        if (running?.isActive == true && app.catalogPlaylistId == playlist.id && ready != null && !ready.isCompleted) return ready
        if (running?.isActive == true && app.catalogPlaylistId != playlist.id) {
            running.cancel()
        }
        if (!app.beginCatalogPull()) {
            val current = app.catalogLiveReady
            if (current != null && !current.isCompleted) return current
            return CompletableDeferred(false)
        }
        progress.live = 0
        progress.movies = 0
        progress.shows = 0
        val liveReady = CompletableDeferred<Boolean>()
        app.catalogLiveReady = liveReady
        app.catalogPlaylistId = playlist.id
        val job = app.appScope.launch(start = CoroutineStart.LAZY) {
            try {
                ingest(app, playlist, liveReady)
            } catch (cancelled: CancellationException) {
                if (!liveReady.isCompleted) liveReady.cancel(cancelled)
                throw cancelled
            } catch (error: Throwable) {
                report("Catalog ingest stopped: ${error.message ?: error.javaClass.simpleName}", error)
                if (!liveReady.isCompleted) liveReady.complete(false)
            } finally {
                app.endCatalogPull(coroutineContext[kotlinx.coroutines.Job]!!)
            }
        }
        app.holdCatalogPull(job)
        job.start()
        return liveReady
    }

    private suspend fun ingest(
        app: OlympusIptvApp,
        playlist: SavedPlaylist,
        liveReady: CompletableDeferred<Boolean>
    ) {
        val db = app.catalogDb
        val login = ProviderAuth.check(playlist)
        app.noteProviderLogin(playlist.id, login)
        if (login == ProviderLoginState.INVALID) {
            report("Provider login was rejected")
            liveReady.complete(false)
            return
        }
        if (!stillCurrent(app, playlist.id)) {
            liveReady.complete(false)
            return
        }
        DispatcharrLive.ensure(playlist)
        repairReplacedChannels(app, db, playlist.id)
        db.repairUsLocalCountries(playlist.id)
        db.repairLiveCountryTags(playlist.id)
        val lowRam = com.olympus.iptv.ui.DeviceForm.isLowRam(app)
        db.beginBulkSearch()
        var reached = false
        val international = app.playlistStore.lineup(playlist.id).includeInternational
        val scoped = playlist.copy(includeInternational = international)
        try {
            if (playlist.type != PlaylistType.XTREAM) {
                val fresh = runCatching { CountryIndex.annotate(loader.load(scoped)) }.getOrNull()
                if (fresh == null) {
                    report("Playlist did not load for ${playlist.name}")
                    liveReady.complete(false)
                    return
                }
                StreamHeaders.remember(app, scoped.id, fresh.liveChannels + fresh.vodChannels)
                val liveHashes = CatalogCache(app).readHashes(scoped.id, CatalogDb.LIVE).toMutableMap()
                store(db, scoped.id, CatalogDb.LIVE, fresh.liveChannels, true, db.knownChannelIds(scoped.id, CatalogDb.LIVE), liveHashes)
                CatalogCache(app).writeHashes(scoped.id, CatalogDb.LIVE, liveHashes)
                db.insertMissing(scoped.id, CatalogDb.LIVE, fresh.liveCategories, emptyList())
                if (fresh.liveChannels.isNotEmpty()) db.dropUnusedCategories(scoped.id, CatalogDb.LIVE)
                reached = true
                liveReady.complete(true)
                if (scoped.includeVod) {
                    val vodHashes = CatalogCache(app).readHashes(scoped.id, CatalogDb.VOD).toMutableMap()
                    store(db, scoped.id, CatalogDb.VOD, fresh.vodChannels, true, db.knownChannelIds(scoped.id, CatalogDb.VOD), vodHashes)
                    CatalogCache(app).writeHashes(scoped.id, CatalogDb.VOD, vodHashes)
                    db.insertMissing(scoped.id, CatalogDb.VOD, fresh.vodCategories, emptyList())
                    if (fresh.vodChannels.isNotEmpty()) db.dropUnusedCategories(scoped.id, CatalogDb.VOD)
                }
                return
            }
            if (lowRam) {

                val live = pullLive(app, db, scoped)
                reached = live || reached
                if (!liveReady.isCompleted) liveReady.complete(live)
                if (scoped.includeVod) {
                    waitForPlayback(app)
                    if (pullShows(app, db, scoped)) reached = true
                    waitForPlayback(app)
                    if (pullMovies(app, db, scoped)) reached = true
                } else {
                    progress.shows = 100
                    progress.movies = 100
                }
            } else {
                coroutineScope {
                    val live = pullLive(app, db, scoped)
                    reached = live || reached
                    if (!liveReady.isCompleted) liveReady.complete(live)
                    if (scoped.includeVod) {
                        waitForPlayback(app)
                        val showJob = async(CatalogLanes.dispatcher(CatalogKind.SHOWS)) { pullShows(app, db, scoped) }
                        val movieJob = async(CatalogLanes.dispatcher(CatalogKind.MOVIES)) { pullMovies(app, db, scoped) }
                        if (showJob.await()) reached = true
                        if (movieJob.await()) reached = true
                    } else {
                        progress.shows = 100
                        progress.movies = 100
                    }
                }
            }
        } finally {
            runCatching { db.endBulkSearch() }.let { }
            runCatching { db.warmSearchIndex() }.let { }
            if (!liveReady.isCompleted) liveReady.complete(false)
            if (reached) {
                synchronized(settled) { settled.add(playlist.id) }
                runCatching {
                    val lineup = app.playlistStore.lineup(playlist.id)
                    if (lineup.includeInternational != true && lineup.hiddenCountries.isNullOrEmpty()) {
                        val home = playlist.homeCountry?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: "us"
                        val hidden = db.countryChoices(playlist.id)
                            .map { it.id }
                            .filter { it != home && it != CountryIndex.OTHER_ID }
                        if (hidden.isNotEmpty()) {
                            app.playlistStore.saveLineup(
                                playlist.id,
                                lineup.copy(
                                    includeInternational = false,
                                    hiddenCountries = hidden,
                                    revision = System.currentTimeMillis()
                                )
                            )
                        }
                    }
                }.let { }
                app.playlistStore.saveLastRefreshAt(playlist.id, System.currentTimeMillis())
            }
        }
    }

    enum class CloudSyncState { UNCHANGED, UPDATED, UNAVAILABLE }

    class CloudSync(
        val state: CloudSyncState,
        val added: Int = 0,
        val categories: List<Category> = emptyList()
    )

    suspend fun syncBucket(app: OlympusIptvApp, playlist: SavedPlaylist, bucket: String): CloudSync =
        pullCloudSync(app, playlist, bucket, full = true)

    suspend fun pullDispatcharrUuids(app: OlympusIptvApp, playlist: SavedPlaylist) {
        if (app.playbackHoldsDevice()) return
        val email = app.playlistStore.session.first()?.email?.trim().orEmpty()
        if (email.isBlank()) return
        val deviceId = app.playlistStore.deviceId()
        val client = LineupClient(app)
        val mobile = withContext(Dispatchers.IO) { client.fetchMobileUuids(email, deviceId) }
        val channels = if (mobile.isNotEmpty()) {
            mobile
        } else {
            val cloud = withContext(Dispatchers.IO) {
                client.fetchCloudCatalog(email, deviceId, CatalogDb.LIVE, 0L, null)
            } ?: return
            if (cloud.unchanged || cloud.channels.isEmpty()) return
            cloud.channels
        }
        app.catalogDb.saveDispatcharrUuids(playlist.id, channels)
        DispatcharrLive.rememberCloudMap(playlist, channels)
        val uuidCount = channels.count { !it.dispatcharrUuid.isNullOrBlank() }
        com.olympus.iptv.AppLog.info("Catalog", "Cloud live catalog carried $uuidCount Dispatcharr UUIDs")
    }

    private suspend fun pullCloudSync(
        app: OlympusIptvApp,
        playlist: SavedPlaylist,
        bucket: String,
        full: Boolean
    ): CloudSync {
        val email = app.playlistStore.session.first()?.email?.trim().orEmpty()
        if (email.isBlank()) {
            report("Cloud $bucket catalog skipped: no signed-in email")
            return CloudSync(CloudSyncState.UNAVAILABLE)
        }
        val deviceId = app.playlistStore.deviceId()
        val client = LineupClient(app)
        val db = app.catalogDb
        val known = db.knownChannelIds(playlist.id, bucket)
        val stampPrefs = app.getSharedPreferences("olympus_cloud_stamps", android.content.Context.MODE_PRIVATE)
        val stampKey = "${playlist.id}:$bucket:uuid1"
        val lastStamp = stampPrefs.getLong(stampKey, 0L)
        val savedEtag = if (known.isNotEmpty()) stampPrefs.getString("$stampKey:etag", null) else null
        val since = if (full || bucket == CatalogDb.LIVE || known.isEmpty()) 0L else lastStamp
        val fetched = runCatching {
            withContext(Dispatchers.IO) {
                client.fetchCloudCatalog(email, deviceId, bucket, since, savedEtag)
            }
        }
        val cloud = fetched.getOrElse { error ->
            report("Cloud $bucket catalog request failed: ${error.message ?: error.javaClass.simpleName}", error)
            return CloudSync(CloudSyncState.UNAVAILABLE)
        }
        if (cloud == null) {
            report("Cloud $bucket catalog request returned nothing")
            return CloudSync(CloudSyncState.UNAVAILABLE)
        }
        rememberCloudValidators(stampPrefs, stampKey, cloud)
        if (cloud.unchanged) {
            if (known.isEmpty()) return CloudSync(CloudSyncState.UNAVAILABLE)
            if (bucket == CatalogDb.LIVE) DispatcharrLive.ensure(playlist)
            return CloudSync(CloudSyncState.UNCHANGED)
        }
        if (cloud.channels.isEmpty() && cloud.categories.isEmpty()) {
            if (cloud.delta) return CloudSync(CloudSyncState.UNCHANGED)
            if (bucket == CatalogDb.LIVE) {
                runCatching {
                    withContext(Dispatchers.IO) {
                        client.pushProviderLogin(playlist, deviceId, email)
                    }
                }.let { }
            }
            report("Cloud $bucket catalog is empty, so the app is loading channels from the provider instead")
            return CloudSync(CloudSyncState.UNAVAILABLE)
        }
        if (bucket == CatalogDb.LIVE) {
            applyCloudGuideIds(db, playlist.id, cloud.channels, stampPrefs)
            app.epgRepository.noteGuideIds(playlist.id)
            db.saveDispatcharrUuids(playlist.id, cloud.channels)
            DispatcharrLive.rememberCloudMap(playlist, cloud.channels)
            val uuidCount = cloud.channels.count { !it.dispatcharrUuid.isNullOrBlank() }
            com.olympus.iptv.AppLog.info("Catalog", "Cloud live catalog carried $uuidCount Dispatcharr UUIDs")
        }
        val cache = CatalogCache(app)
        val hashes = cache.readHashes(playlist.id, bucket).toMutableMap()
        val inserted = db.insertMissing(playlist.id, bucket, cloud.categories, emptyList())
        val added = store(db, playlist.id, bucket, cloud.channels, bucket != CatalogDb.SERIES, known, hashes)
        if (!cloud.delta && cloud.channels.isNotEmpty()) db.dropUnusedCategories(playlist.id, bucket)
        if (!cloud.delta && cloud.channels.size >= 100) {
            val cloudSmallerThanSaved = bucket == CatalogDb.LIVE &&
                known.isNotEmpty() &&
                cloud.channels.size < known.size
            if (!cloudSmallerThanSaved) {
                db.pruneMissingChannels(
                    playlist.id,
                    bucket,
                    cloud.channels.mapTo(HashSet(cloud.channels.size)) { it.id }
                )
            } else {
                com.olympus.iptv.AppLog.info(
                    "Catalog",
                    "Cloud live catalog carried ${cloud.channels.size} channels; kept ${known.size} saved channels"
                )
            }
        }
        cache.writeHashes(playlist.id, bucket, hashes)
        return CloudSync(CloudSyncState.UPDATED, added, inserted.categories)
    }

    private fun rememberCloudValidators(
        prefs: android.content.SharedPreferences,
        stampKey: String,
        cloud: LineupClient.CloudCatalogResponse
    ) {
        if (cloud.unchanged) return
        val editor = prefs.edit()
        var changed = false
        if (cloud.stamp > 0L) {
            editor.putLong(stampKey, cloud.stamp)
            changed = true
        }
        if (!cloud.etag.isNullOrBlank()) {
            editor.putString("$stampKey:etag", cloud.etag)
            changed = true
        }
        if (changed) editor.apply()
    }

    private fun applyCloudGuideIds(
        db: CatalogDb,
        playlistId: String,
        channels: List<Channel>,
        stampPrefs: android.content.SharedPreferences
    ) {
        if (channels.isEmpty()) return
        val epgIds = HashMap<String, String>()
        for (channel in channels) {
            val epgId = channel.epgChannelId?.trim().orEmpty()
            if (epgId.isEmpty() || com.olympus.iptv.data.NameStrip.isDummyEpgId(epgId)) continue
            epgIds[channel.id] = epgId
        }
        if (epgIds.isEmpty()) return
        val idsKey = "$playlistId:epgIds"
        val idsMark = epgIds.hashCode()
        if (stampPrefs.getInt(idsKey, 0) == idsMark) return
        db.patchLiveEpgChannelIds(playlistId, epgIds)
        stampPrefs.edit().putInt(idsKey, idsMark).apply()
        com.olympus.iptv.AppLog.info("Catalog", "Cloud live catalog carried ${epgIds.size} guide ids")
    }

    fun repairSavedStreams(app: OlympusIptvApp, playlistId: String) {
        repairReplacedChannels(app, app.catalogDb, playlistId)
    }

    private fun repairReplacedChannels(app: OlympusIptvApp, db: CatalogDb, playlistId: String) {
        val prefs = app.getSharedPreferences("olympus_cloud_stamps", android.content.Context.MODE_PRIVATE)
        val key = "$playlistId:streamRepair"
        if (prefs.getInt(key, 0) == 4) return
        val repaired = db.repairReplacedLiveChannels(playlistId)
        prefs.edit().putInt(key, 4).apply()
        com.olympus.iptv.AppLog.info("Catalog", "Repaired $repaired channel addresses from the current ids")
    }

    private suspend fun pullLive(
        app: OlympusIptvApp,
        db: CatalogDb,
        playlist: SavedPlaylist
    ): Boolean {
        if (!stillCurrent(app, playlist.id)) return false
        if (pullCloudSync(app, playlist, CatalogDb.LIVE, full = true).state != CloudSyncState.UNAVAILABLE) {
            progress.live = 100
            return true
        }
        com.olympus.iptv.AppLog.info("Catalog", "Cloud live catalog was not ready; loading channels from the provider")
        progress.live = 1
        val fresh = runCatching {
            CountryIndex.annotate(
                loader.loadLive(playlist, onPercent = { value ->
                    progress.live = value.coerceIn(1, 99)
                })
            )
        }.getOrNull()
        if (!stillCurrent(app, playlist.id)) return false
        if (fresh != null && (fresh.liveChannels.isNotEmpty() || fresh.liveCategories.isNotEmpty())) {
            StreamHeaders.remember(app, playlist.id, fresh.liveChannels)
            val liveHashes = CatalogCache(app).readHashes(playlist.id, CatalogDb.LIVE).toMutableMap()
            store(db, playlist.id, CatalogDb.LIVE, fresh.liveChannels, true, db.knownChannelIds(playlist.id, CatalogDb.LIVE), liveHashes)
            CatalogCache(app).writeHashes(playlist.id, CatalogDb.LIVE, liveHashes)
            db.insertMissing(playlist.id, CatalogDb.LIVE, fresh.liveCategories, emptyList())
            if (fresh.liveChannels.isNotEmpty()) db.dropUnusedCategories(playlist.id, CatalogDb.LIVE)
            db.repairUsLocalCountries(playlist.id)
            db.repairLiveCountryTags(playlist.id)
            progress.live = 100
            com.olympus.iptv.AppLog.info("Catalog", "Provider live catalog stored ${fresh.liveChannels.size} channels")
            return true
        }
        val saved = db.readCategoriesOnly(playlist.id, CatalogDb.LIVE)
        if (saved.isNotEmpty()) {
            db.repairUsLocalCountries(playlist.id)
            db.repairLiveCountryTags(playlist.id)
            report("Cloud live catalog was not ready; kept the saved channels")
            progress.live = 100
            return true
        }
        report("Live catalog did not load from the cloud or the provider")
        return false
    }

    private suspend fun pullMovies(
        app: OlympusIptvApp,
        db: CatalogDb,
        playlist: SavedPlaylist,
    ): Boolean {
        waitForPlayback(app)
        if (!stillCurrent(app, playlist.id)) return false
        if (pullCloudSync(app, playlist, CatalogDb.VOD, full = true).state != CloudSyncState.UNAVAILABLE) {
            progress.movies = 100
            return true
        }
        com.olympus.iptv.AppLog.info("Catalog", "Cloud movie catalog was not ready; loading movies from the provider")
        val movieNames = runCatching { XtreamClient().vodCategories(playlist) }.getOrDefault(emptyList())
        if (movieNames.isNotEmpty()) {
            db.insertMissing(playlist.id, CatalogDb.VOD, movieNames, emptyList())
            com.olympus.iptv.AppLog.info("Catalog", "Provider movie groups stored ${movieNames.size}")
        }
        val savedMovies = db.bucketCounts(playlist.id)[1]
        var names = movieNames
        if (savedMovies > 0 && (names.isEmpty() || db.needsNamedGroups(playlist.id, CatalogDb.VOD))) {
            delay(20_000L)
            names = runCatching { XtreamClient().vodCategories(playlist) }.getOrDefault(emptyList())
            if (names.isNotEmpty()) {
                db.insertMissing(playlist.id, CatalogDb.VOD, names, emptyList())
                com.olympus.iptv.AppLog.info("Catalog", "Provider movie groups stored ${names.size}")
            }
        }
        if (savedMovies > 0 && db.needsNamedGroups(playlist.id, CatalogDb.VOD)) {
            recoverLibraryGroupNames(db, playlist)
        }
        if (savedMovies > 0 && db.needsNamedGroups(playlist.id, CatalogDb.VOD)) {
            app.appScope.launch {
                repeat(8) {
                    delay(90_000L)
                    waitForPlayback(app)
                    if (!db.needsNamedGroups(playlist.id, CatalogDb.VOD)) return@launch
                    val retry = runCatching { XtreamClient().vodCategories(playlist) }.getOrDefault(emptyList())
                    if (retry.isNotEmpty()) {
                        db.insertMissing(playlist.id, CatalogDb.VOD, retry, emptyList())
                        com.olympus.iptv.AppLog.info("Catalog", "Provider movie groups stored ${retry.size}")
                    }
                    if (db.needsNamedGroups(playlist.id, CatalogDb.VOD)) recoverLibraryGroupNames(db, playlist)
                    if (!db.needsNamedGroups(playlist.id, CatalogDb.VOD)) return@launch
                }
            }
        }
        if (savedMovies > 0 && names.isNotEmpty()) {
            progress.movies = 100
            com.olympus.iptv.AppLog.info("Catalog", "Kept $savedMovies saved movies and refreshed group names")
            return true
        }
        if (savedMovies > 0 && !db.needsNamedGroups(playlist.id, CatalogDb.VOD)) {
            progress.movies = 100
            com.olympus.iptv.AppLog.info("Catalog", "Kept $savedMovies saved movies and refreshed group names")
            return true
        }
        if (savedMovies > 0) {
            progress.movies = 100
            com.olympus.iptv.AppLog.info("Catalog", "Cloud movie catalog was not ready; kept the saved movies")
            return true
        }
        val fresh = runCatching { loader.loadMovies(playlist) }.getOrNull()
        if (fresh != null && (fresh.vodChannels.isNotEmpty() || fresh.vodCategories.isNotEmpty())) {
            val vodHashes = CatalogCache(app).readHashes(playlist.id, CatalogDb.VOD).toMutableMap()
            store(db, playlist.id, CatalogDb.VOD, fresh.vodChannels, true, db.knownChannelIds(playlist.id, CatalogDb.VOD), vodHashes)
            CatalogCache(app).writeHashes(playlist.id, CatalogDb.VOD, vodHashes)
            db.insertMissing(playlist.id, CatalogDb.VOD, fresh.vodCategories, emptyList())
            if (fresh.vodChannels.isNotEmpty()) db.dropUnusedCategories(playlist.id, CatalogDb.VOD)
            if (db.needsNamedGroups(playlist.id, CatalogDb.VOD)) recoverLibraryGroupNames(db, playlist)
            progress.movies = 100
            return true
        }
        if (db.readCategoriesOnly(playlist.id, CatalogDb.VOD).isNotEmpty()) {
            report("Cloud movie catalog was not ready; kept the saved movies")
            progress.movies = 100
            return true
        }
        report("Movie catalog did not load from the cloud or the provider")
        return false
    }

    private suspend fun pullShows(
        app: OlympusIptvApp,
        db: CatalogDb,
        playlist: SavedPlaylist,
    ): Boolean {
        waitForPlayback(app)
        if (!stillCurrent(app, playlist.id)) return false
        if (pullCloudSync(app, playlist, CatalogDb.SERIES, full = true).state != CloudSyncState.UNAVAILABLE) {
            progress.shows = 100
            return true
        }
        com.olympus.iptv.AppLog.info("Catalog", "Cloud shows catalog was not ready; loading shows from the provider")
        val showNames = runCatching { XtreamClient().seriesCategories(playlist) }.getOrDefault(emptyList())
        if (showNames.isNotEmpty()) {
            db.insertMissing(playlist.id, CatalogDb.SERIES, showNames, emptyList())
            com.olympus.iptv.AppLog.info("Catalog", "Provider show groups stored ${showNames.size}")
        }
        val savedShows = db.bucketCounts(playlist.id)[2]
        if (savedShows > 0 && db.needsNamedGroups(playlist.id, CatalogDb.SERIES)) {
            recoverLibraryGroupNames(db, playlist)
        }
        if (savedShows > 0) {
            progress.shows = 100
            com.olympus.iptv.AppLog.info("Catalog", "Cloud shows catalog was not ready; kept the saved shows")
            return true
        }
        val fresh = runCatching { loader.loadShows(playlist) }.getOrNull()
        val showChannels = fresh?.seriesChannels.orEmpty()
        val showCategories = fresh?.seriesCategories.orEmpty()
        if (showChannels.isNotEmpty() || showCategories.isNotEmpty()) {
            val showHashes = CatalogCache(app).readHashes(playlist.id, CatalogDb.SERIES).toMutableMap()
            store(db, playlist.id, CatalogDb.SERIES, showChannels, false, db.knownChannelIds(playlist.id, CatalogDb.SERIES), showHashes)
            CatalogCache(app).writeHashes(playlist.id, CatalogDb.SERIES, showHashes)
            db.insertMissing(playlist.id, CatalogDb.SERIES, showCategories, emptyList())
            if (showChannels.isNotEmpty()) db.dropUnusedCategories(playlist.id, CatalogDb.SERIES)
            progress.shows = 100
            return true
        }
        if (db.readCategoriesOnly(playlist.id, CatalogDb.SERIES).isNotEmpty()) {
            report("Cloud shows catalog was not ready; kept the saved shows")
            progress.shows = 100
            return true
        }
        report("Shows catalog did not load from the cloud or the provider")
        return false
    }

    private suspend fun recoverLibraryGroupNames(
        db: CatalogDb,
        playlist: SavedPlaylist
    ) {
        val loaded = runCatching { XtreamClient().libraryStreamGroups(playlist) }.getOrElse { error ->
            com.olympus.iptv.AppLog.error("Catalog", "Playlist group names did not load: ${error.message}", error)
            return
        }
        if (loaded.first.isNotEmpty()) {
            val movies = db.applyStreamGroupNames(playlist.id, CatalogDb.VOD, loaded.first)
            com.olympus.iptv.AppLog.info("Catalog", "Movie group names recovered $movies")
        }
        if (loaded.second.isNotEmpty()) {
            val shows = db.applyStreamGroupNames(playlist.id, CatalogDb.SERIES, loaded.second)
            com.olympus.iptv.AppLog.info("Catalog", "Show group names recovered $shows")
        }
    }

    private suspend fun stillCurrent(app: OlympusIptvApp, playlistId: String): Boolean {
        return app.playlistStore.session.first()?.id == playlistId
    }

    private fun store(
        db: CatalogDb,
        playlistId: String,
        bucket: String,
        channels: List<Channel>,
        tag: Boolean,
        known: MutableSet<String>,
        hashes: MutableMap<String, Int>
    ): Int {
        if (channels.isEmpty()) return 0
        val changed = CatalogDelta.writes(hashes, channels, known)
        if (changed.isNotEmpty()) {
            val rows = if (tag) CountryIndex.tagChannels(changed) else changed
            db.insertMissing(playlistId, bucket, emptyList(), rows)
            for (channel in changed) known.add(channel.id)
        }
        for (channel in channels) hashes[channel.id] = CatalogDelta.rowHash(channel)
        return changed.size
    }

    private suspend fun <T> pipeBatches(
        write: (List<Channel>) -> Unit,
        read: suspend ((List<Channel>) -> Unit) -> T
    ): T = coroutineScope {
        val incoming = BatchChannel<List<Channel>>(4)
        val writer = launch(Dispatchers.IO) {
            for (batch in incoming) write(batch)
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

    private suspend fun waitForPlayback(@Suppress("UNUSED_PARAMETER") app: OlympusIptvApp) {
        // Catalog refresh stays on background threads and continues during playback.
    }
}
