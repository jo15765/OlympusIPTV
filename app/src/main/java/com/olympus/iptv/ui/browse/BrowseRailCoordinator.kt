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
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.first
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
import com.olympus.iptv.remind.RemindPrompt
import com.olympus.iptv.remind.ReminderStore
import com.olympus.iptv.playlist.GroupLock
import com.olympus.iptv.playlist.LineupClient
import com.olympus.iptv.playlist.LoadedPlaylist
import com.olympus.iptv.playlist.PinAlert
import com.olympus.iptv.playlist.PlaylistLoader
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
import java.text.NumberFormat

internal fun BrowseActivity.indexSection(sectionNow: GuideSection, channels: List<Channel>) {
        if (channels.isEmpty()) return
        when (sectionNow) {
            GuideSection.TV -> if (liveIndexing || liveByCategory.isNotEmpty()) return
            GuideSection.MOVIES -> if (vodIndexing || vodByCategory.isNotEmpty()) return
            GuideSection.SHOWS -> if (seriesIndexing || seriesByCategory.isNotEmpty()) return
        }
        when (sectionNow) {
            GuideSection.TV -> liveIndexing = true
            GuideSection.MOVIES -> vodIndexing = true
            GuideSection.SHOWS -> seriesIndexing = true
        }
        val generation = when (sectionNow) {
            GuideSection.TV -> ++liveIndexGeneration
            GuideSection.MOVIES -> ++vodIndexGeneration
            GuideSection.SHOWS -> ++seriesIndexGeneration
        }
        lifecycleScope.launch(Dispatchers.Default) {
            val startedNs = System.nanoTime()
            val indexed = indexChannels(channels)
            if (com.olympus.iptv.BuildConfig.DEBUG) {
                val ms = (System.nanoTime() - startedNs) / 1_000_000L
                com.olympus.iptv.AppLog.info("Catalog", "Indexed ${sectionNow.name} ${channels.size} titles in ${ms}ms")
            }
            withContext(Dispatchers.Main) {
                if (isDestroyed || generation != generationFor(sectionNow)) return@withContext
                when (sectionNow) {
                    GuideSection.TV -> {
                        liveByCategory = indexed.first
                        liveById = indexed.second
                        liveIndexing = false
                    }
                    GuideSection.MOVIES -> {
                        vodByCategory = indexed.first
                        vodById = indexed.second
                        vodIndexing = false
                    }
                    GuideSection.SHOWS -> {
                        seriesByCategory = indexed.first
                        seriesById = indexed.second
                        seriesIndexing = false
                    }
                }
                val showsNeedMovies = sectionNow == GuideSection.MOVIES &&
                    section == GuideSection.SHOWS &&
                    source?.seriesChannels.isNullOrEmpty()
                if (binding.groupColumn.visibility == View.VISIBLE && (section == sectionNow || showsNeedMovies)) {
                    showChannels()
                }
            }
        }
    }

internal fun BrowseActivity.ensureSectionIndex(sectionNow: GuideSection) {
        val data = source ?: return
        when (sectionNow) {
            GuideSection.TV -> if (liveByCategory.isEmpty()) indexSection(GuideSection.TV, data.liveChannels)
            GuideSection.MOVIES -> if (vodByCategory.isEmpty()) indexSection(GuideSection.MOVIES, data.vodChannels)
            GuideSection.SHOWS -> {
                val series = data.seriesChannels.orEmpty()
                if (series.isNotEmpty()) {
                    if (seriesByCategory.isEmpty()) indexSection(GuideSection.SHOWS, series)
                } else if (vodByCategory.isEmpty()) {
                    indexSection(GuideSection.MOVIES, data.vodChannels)
                }
            }
        }
    }

internal fun BrowseActivity.tightenNavRail() {
        val inner = binding.navRail.getChildAt(0) as? android.view.ViewGroup ?: return
        val labels = listOf(
            binding.btnSearch,
            binding.tabSports,
            binding.tabLive,
            binding.tabVod,
            binding.tabShows,
            binding.navFresh,
            binding.tabMusic,
            binding.btnSources,
            binding.btnLibrary,
            binding.btnRecord,
            binding.navQueue,
            binding.navRemind,
            binding.btnAdmin,
            binding.refreshLine
        )
        var needed = 0
        val density = resources.displayMetrics.density
        val icon = 32 * density
        val measured = labels
        for (label in measured) {
            if (label.visibility != View.VISIBLE) continue
            val text = label.text?.toString().orEmpty()
            if (text.isEmpty()) continue
            val reach = inner.paddingLeft + label.paddingLeft + icon +
                label.paint.measureText(text) + label.paddingRight + inner.paddingRight
            if (reach > needed) needed = reach.toInt()
        }
        if (binding.playlistTitle.visibility == View.VISIBLE) {
            val title = binding.playlistTitle
            val header = inner.paddingLeft + title.paddingLeft +
                title.paint.measureText(title.text?.toString().orEmpty()) +
                title.paddingRight + inner.paddingRight
            if (header > needed) needed = header.toInt()
        }
        if (needed <= 0) return
        val params = binding.navRail.layoutParams
        if (params.width == needed) return
        params.width = needed
        binding.navRail.layoutParams = params
    }

internal fun BrowseActivity.railBrowse(): Boolean =
        !(touchPrimary && com.olympus.iptv.ui.DeviceForm.isCompact(this))

internal fun BrowseActivity.openFresh(sectionNow: GuideSection) {
        openFreshBrowse(
            if (sectionNow == GuideSection.SHOWS) PlaylistLoader.FRESH_SHOWS_ID
            else PlaylistLoader.FRESH_MOVIES_ID
        )
    }

internal fun BrowseActivity.openFreshBrowse(categoryId: String = PlaylistLoader.FRESH_MOVIES_ID) {
        if (holdForLocalDb()) return
        val saved = playlist ?: return
        freshBrowse = true
        landOnOpened = false
        guideMenu = if (railBrowse()) GuideMenu.CHANNELS else GuideMenu.GROUPS
        previousMenu = guideMenu
        armGroupFocus()
        ensureSavedBuckets(false)
        ensureLibrary(GuideSection.MOVIES)
        ensureLibrary(GuideSection.SHOWS)
        (application as OlympusIptvApp).warmFresh(saved.id)
        val shows = categoryId == PlaylistLoader.FRESH_SHOWS_ID
        section = if (shows) GuideSection.SHOWS else GuideSection.MOVIES
        kind = ContentKind.VOD
        selectedCategoryId = if (shows) PlaylistLoader.FRESH_SHOWS_ID else PlaylistLoader.FRESH_MOVIES_ID
        selectedCategoryName = getString(if (shows) R.string.fresh_shows else R.string.fresh_movies)
        skipGuideTransition = true
        applyChannelLayout()
        render(restoreFocus = false, reloadChannels = false)
        showGuide()
        paintFreshNav()
        binding.categoryList.post {
            if (isDestroyed || !freshBrowse) return@post
            showChannels()
            focusGroups()
        }
        lifecycleScope.launch {
            repeat(8) {
                val movies = withContext(Dispatchers.IO) { freshCardsFor(saved.id, CatalogDb.VOD).size }
                val showsCount = withContext(Dispatchers.IO) { freshCardsFor(saved.id, CatalogDb.SERIES).size }
                if (isDestroyed || !freshBrowse) return@launch
                paintFreshCounts(movies, showsCount)
                if (movies > 0 && showsCount > 0) return@launch
                delay(250)
            }
        }
    }

internal fun BrowseActivity.paintFreshNav() {
        if (!viewReady()) return
        binding.tabLive.isSelected = !freshBrowse && section == GuideSection.TV
        binding.tabVod.isSelected = !freshBrowse && section == GuideSection.MOVIES
        binding.tabShows.isSelected = !freshBrowse && section == GuideSection.SHOWS
        binding.navFresh.isSelected = freshBrowse
    }

internal fun BrowseActivity.freshCategoryIds(): Boolean =
        selectedCategoryId == PlaylistLoader.FRESH_ID ||
            selectedCategoryId == PlaylistLoader.FRESH_MOVIES_ID ||
            selectedCategoryId == PlaylistLoader.FRESH_SHOWS_ID

internal fun BrowseActivity.localDbBusy(): Boolean =
        localDbHold || localDbPull?.isActive == true

internal fun BrowseActivity.holdForLocalDb(): Boolean {
        if (!localDbBusy()) return false
        panes.adminOrNull?.localDbCancel?.requestFocus()
        return true
    }

internal fun BrowseActivity.openSection(next: GuideSection, moveFocus: Boolean = true) {
        if (holdForLocalDb()) return
        val leavingFresh = freshBrowse
        freshBrowse = false
        lastFreshPaintId = null
        if (railBrowse()) {
            val showing = !leavingFresh &&
                next == section &&
                guideMenu == GuideMenu.CHANNELS &&
                binding.groupColumn.visibility == View.VISIBLE
            if (showing) {
                if (moveFocus) {
                    armGroupFocus()
                    focusGroups()
                }
                return
            }
            setSection(next, moveFocus)
            return
        }
        if (!leavingFresh &&
            next == section &&
            binding.groupColumn.visibility == View.VISIBLE &&
            guideMenu == GuideMenu.GROUPS
        ) {
            armGroupFocus()
            focusGroups()
            return
        }
        setSection(next)
    }

internal fun BrowseActivity.setSection(next: GuideSection, moveFocus: Boolean = true) {
        freshBrowse = false
        lastFreshPaintId = null
        if (next != GuideSection.TV) {
            ensureSavedBuckets(false)
            ensureLibrary(next)
        }
        landOnOpened = false
        guideMenu = if (railBrowse()) GuideMenu.CHANNELS else GuideMenu.GROUPS
        previousMenu = guideMenu
        if (moveFocus) armGroupFocus() else landOnGroups = false

        landOnContinue = next != GuideSection.TV
        if (next != section) captureChannelPane()
        if (next == GuideSection.MOVIES || next == GuideSection.SHOWS) {
            sectionOpenedAt = SystemClock.elapsedRealtime()
            sectionOpened = next
        } else {
            sectionOpened = null
        }
        section = next
        if (next != GuideSection.TV) {
            val saved = playlist
            if (saved != null) {
                val app = application as OlympusIptvApp
                app.warmFresh(saved.id)
                app.appScope.launch(Dispatchers.IO) {
                    app.epgRepository.loadStoredGuideMisses(saved.id)
                }
            }
        }
        if (next != GuideSection.SHOWS) {
            episodePrefetchJob?.cancel()
            episodePrefetchIds = emptyList()
        }
        if (next != GuideSection.TV && categoryAdapter.currentGenreFilter() != CategoryAdapter.GenreFilter.ALL) {
            categoryAdapter.setGenreFilter(CategoryAdapter.GenreFilter.ALL)
            paintGroupGenreChips()
        }
        (binding.categoryList.layoutManager as? androidx.recyclerview.widget.GridLayoutManager)?.let { glm ->
            val targetSpan = if (railBrowse()) 1 else com.olympus.iptv.ui.DeviceForm.categoryColumns(this)
            if (glm.spanCount != targetSpan) {
                glm.spanCount = targetSpan
                binding.categoryList.recycledViewPool.clear()
            }
        }
        applyChannelLayout()
        kind = if (next == GuideSection.TV) ContentKind.LIVE else ContentKind.VOD
        val returning = sectionPanes[next]
        selectedCategoryId = if (returning != null && returning.channels.isNotEmpty()) {
            returning.categoryId
        } else {
            PlaylistLoader.FAVORITES_ID
        }
        skipGuideTransition = true
        deferProgramGuide = true
        if (renderedSection != next || categoryAdapter.itemCount == 0 || selectedCategoryId == PlaylistLoader.FRESH_MOVIES_ID || selectedCategoryId == PlaylistLoader.FRESH_SHOWS_ID) {
            render(restoreFocus = false, reloadChannels = false)
        }
        showGuide()
        deferProgramGuide = false
        paintFreshNav()
        rememberGuideSection(next)
        paintHomeContinue()
        val opened = next
        binding.categoryList.post {
            if (isDestroyed || section != opened) return@post
            val pane = sectionPanes[opened]
            if (pane != null && pane.channels.isNotEmpty() && selectedCategoryId == pane.categoryId) {
                restoreChannelPane(pane)
            } else if (binding.contentColumn.visibility == View.VISIBLE) {
                showChannels()
            }
        }
        if (moveFocus) {
            if (landOnContinue && binding.homeContinue.visibility == View.VISIBLE) {
                focusHomeContinue()
            } else {
                focusGroups()
            }
        }
    }

internal fun BrowseActivity.rememberGuideSection(next: GuideSection) {
        val key = when (next) {
            GuideSection.TV -> "live"
            GuideSection.MOVIES -> "vod"
            GuideSection.SHOWS -> "series"
        }
        (application as OlympusIptvApp).appScope.launch {
            runCatching { (application as OlympusIptvApp).playlistStore.saveLastGuideSection(key) }.let { }
        }
    }

internal fun BrowseActivity.showDevicePane() {
        settingsReturnCard = panes.cardAdminWeb
        epgPrefetchJob?.cancel()
        binding.btnAdmin.isSelected = true
        binding.btnAbout.isSelected = false
        binding.tabLive.isSelected = false
        binding.tabVod.isSelected = false
        binding.tabShows.isSelected = false
        binding.navFresh.isSelected = false
        binding.groupColumn.visibility = View.GONE
        binding.contentDivider.visibility = View.GONE
        binding.contentColumn.visibility = View.GONE
        binding.programPane.visibility = View.GONE
        binding.blankPane.visibility = View.GONE
        panes.hideAllSettingPanes()
        panes.ensureDevice().root.visibility = View.VISIBLE
        hidePreviewChrome()
        panes.deviceBack.post { panes.deviceBack.requestFocus() }
        val knownEmail = playlist?.email?.trim().orEmpty()
        if (knownEmail.isNotBlank()) panes.deviceEmailValue.text = knownEmail
        showDashboardUrl(LineupClient.peekDashboardUrl() ?: com.olympus.iptv.portal.DashboardHost.url())
        lifecycleScope.launch {
            if (knownEmail.isBlank()) {
                val email = (application as OlympusIptvApp).playlistStore.session.first()?.email?.trim().orEmpty()
                if (email.isNotBlank() && panes.isDeviceVisible()) {
                    panes.deviceEmailValue.text = email
                }
            }
            val url = runCatching { LineupClient(screen()).dashboardAddress() }.getOrNull()
            if (!url.isNullOrBlank() && panes.isDeviceVisible()) {
                showDashboardUrl(url)
            }
        }
    }

internal fun BrowseActivity.showAboutPane(fromAdmin: Boolean = false) {
        settingsReturnCard = if (fromAdmin) panes.cardAdminAbout else null
        rememberReturnScreen()
        epgPrefetchJob?.cancel()
        binding.btnAbout.isSelected = true
        binding.btnAdmin.isSelected = false
        binding.tabLive.isSelected = false
        binding.tabVod.isSelected = false
        binding.tabShows.isSelected = false
        binding.navFresh.isSelected = false
        binding.groupColumn.visibility = View.GONE
        binding.contentDivider.visibility = View.GONE
        binding.contentColumn.visibility = View.GONE
        binding.programPane.visibility = View.GONE
        binding.blankPane.visibility = View.GONE
        panes.hideAllSettingPanes()
        panes.ensureAbout().root.visibility = View.VISIBLE
        paintRunningBuild()
        hidePreviewChrome()
        updateGroupClock()
        paintBreadcrumb(getString(R.string.nav_about))
        if (touchPrimary) {
            binding.mobileTopBar.visibility = View.VISIBLE
            binding.mobileBack.visibility = View.VISIBLE
            binding.mobileTitle.text = getString(R.string.nav_about)
            paintBottomTabs()
            paintMobileSettingsChips()
        }
    }

internal fun BrowseActivity.showAdminPane(focus: View = panes.cardAdminRefresh) {
        settingsReturnCard = null
        rememberReturnScreen()
        epgPrefetchJob?.cancel()
        binding.btnAdmin.isSelected = true
        binding.btnAbout.isSelected = false
        binding.tabLive.isSelected = false
        binding.tabVod.isSelected = false
        binding.tabShows.isSelected = false
        binding.navFresh.isSelected = false
        binding.groupColumn.visibility = View.GONE
        binding.contentDivider.visibility = View.GONE
        binding.contentColumn.visibility = View.GONE
        binding.programPane.visibility = View.GONE
        binding.blankPane.visibility = View.GONE
        panes.hideAllSettingPanes()
        val admin = panes.ensureAdmin()
        admin.adminCards.visibility = View.VISIBLE
        admin.adminTools.visibility = View.GONE
        admin.root.visibility = View.VISIBLE
        hidePreviewChrome()
        updateGroupClock()
        paintRunningBuild()
        paintAdminParentalSummary()
        paintProviderHealth()
        paintBreadcrumb(getString(R.string.nav_admin))
        if (touchPrimary) {
            binding.mobileTopBar.visibility = View.VISIBLE
            binding.mobileBack.visibility = View.VISIBLE
            binding.mobileTitle.text = getString(R.string.nav_admin)
            paintBottomTabs()
            paintMobileSettingsChips()
        }
        focus.post {
            if (!isDestroyed && focus.isShown) focus.requestFocus()
        }
    }

internal fun BrowseActivity.showAdminTools() {
        settingsReturnCard = panes.cardAdminSetup
        val admin = panes.ensureAdmin()
        admin.root.visibility = View.VISIBLE
        admin.adminCards.visibility = View.GONE
        admin.adminTools.visibility = View.VISIBLE
        paintRunningBuild()
        paintAdminParentalSummary()
        paintProviderHealth()
        admin.adminToolsBack.post { admin.adminToolsBack.requestFocus() }
    }

internal fun BrowseActivity.paintRunningBuild() {
        val label = getString(R.string.admin_build, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
        panes.adminOrNull?.adminBuild?.text = label
        panes.adminOrNull?.cardAdminAboutDetail?.text = getString(R.string.settings_about_detail, BuildConfig.VERSION_NAME)
        panes.aboutOrNull?.aboutBuild?.text = label
    }

internal fun BrowseActivity.paintAdminParentalSummary() {
        if (!viewReady()) return
        lifecycleScope.launch {
            val prefs = withContext(Dispatchers.IO) {
                (application as OlympusIptvApp).playlistStore.devicePrefs()
            }
            if (isDestroyed) return@launch
            val locked = activeConfig.groupPins.orEmpty().size
            val base = if (locked <= 0) {
                getString(R.string.admin_parental_none, prefs.parentalTimeoutMinutes)
            } else {
                getString(R.string.admin_parental_summary, locked, prefs.parentalTimeoutMinutes)
            }
            val quiet = getString(if (prefs.quietHours) R.string.admin_quiet_on else R.string.admin_quiet_off)
            panes.adminOrNull?.let { admin ->
                admin.adminParentalSummary.text = base + quiet
                admin.adminQuietToggle.text = getString(
                    if (prefs.quietHours) R.string.quiet_hours_on else R.string.quiet_hours_off
                )
                admin.adminQuietSchedule.text = getString(
                    R.string.admin_quiet_schedule,
                    clockLabel(prefs.quietStartMinute),
                    clockLabel(prefs.quietEndMinute)
                )
            }
            paintParentalChip(locked)
            paintLastGroupChip()
        }
    }

internal fun BrowseActivity.paintProviderHealth() {
        val saved = playlist ?: return
        if (saved.type != com.olympus.iptv.data.PlaylistType.XTREAM) {
            panes.adminOrNull?.adminHealth?.text = ""
            return
        }
        lifecycleScope.launch {
            val app = application as OlympusIptvApp
            val status = withContext(Dispatchers.IO) {
                runCatching { com.olympus.iptv.playlist.XtreamClient().accountStatus(saved) }.getOrNull()
            }
            val synced = withContext(Dispatchers.IO) { app.playlistStore.lastRefreshAt(saved.id) }
            if (isDestroyed) return@launch
            val whenText = if (synced <= 0L) getString(R.string.health_never) else
                android.text.format.DateUtils.getRelativeTimeSpanString(synced).toString()
            val line = if (status == null) {
                getString(R.string.health_epg_only, whenText)
            } else {
                getString(
                    R.string.health_status,
                    status.status,
                    status.activeConnections,
                    status.maxConnections,
                    status.expires,
                    whenText
                )
            }
            panes.adminOrNull?.adminHealth?.text = line
            panes.adminOrNull?.cardAdminRefreshWhen?.text = getString(R.string.settings_last_synced, whenText)
        }
    }

internal fun BrowseActivity.startLocalDbPull() {
        val saved = playlist ?: return
        if (localDbBusy()) return
        val admin = panes.ensureAdmin()
        localDbReturnId = admin.cardAdminForce.id
        admin.localDbBlock.visibility = View.VISIBLE
        admin.localDbTitle.setText(R.string.settings_force_title)
        admin.localDbStatus.setText(R.string.settings_force_running)
        admin.localDbCancel.post { admin.localDbCancel.requestFocus() }
        val app = application as OlympusIptvApp
        localDbPull = lifecycleScope.launch {
            val ok = try {
                val running = app.catalogRefresh
                running?.cancel()
                running?.join()
                withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val prefs = app.getSharedPreferences("olympus_cloud_stamps", android.content.Context.MODE_PRIVATE)
                    prefs.edit()
                        .remove("${saved.id}:${com.olympus.iptv.playlist.CatalogDb.LIVE}")
                        .remove("${saved.id}:${com.olympus.iptv.playlist.CatalogDb.VOD}")
                        .remove("${saved.id}:${com.olympus.iptv.playlist.CatalogDb.SERIES}")
                        .apply()
                }
                val loaded = com.olympus.iptv.playlist.CatalogIngest.start(app, saved).await()
                app.appScope.launch(Dispatchers.IO) {
                    runCatching { app.epgRepository.forceGuide(saved) }
                }
                loaded
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                false
            }
            if (!isActive || isDestroyed) return@launch
            localDbPull = null
            localDbHold = true
            val dialog = android.app.AlertDialog.Builder(this@startLocalDbPull)
                .setTitle(R.string.settings_force_done_title)
                .setMessage(if (ok) R.string.settings_force_done_body else R.string.settings_force_failed)
                .setCancelable(true)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    localDbHold = false
                    panes.adminOrNull?.localDbBlock?.visibility = View.GONE
                    showAdminPane(panes.ensureAdmin().cardAdminForce)
                }
                .setOnCancelListener {
                    localDbHold = false
                    panes.adminOrNull?.localDbBlock?.visibility = View.GONE
                }
                .create()
            com.olympus.iptv.ui.DialogChrome.dress(dialog)
            dialog.show()
        }
    }

internal fun BrowseActivity.startFullCatalogRefresh() {
        val saved = playlist ?: return
        if (localDbBusy()) return
        val admin = panes.ensureAdmin()
        localDbReturnId = admin.cardAdminRefreshAll.id
        admin.localDbBlock.visibility = View.VISIBLE
        admin.localDbTitle.setText(R.string.settings_refresh_all_title)
        admin.localDbStatus.setText(R.string.settings_refresh_all_running)
        admin.localDbCancel.post { admin.localDbCancel.requestFocus() }
        val app = application as OlympusIptvApp
        localDbPull = lifecycleScope.launch {
            val ok = try {
                val running = app.catalogRefresh
                running?.cancel()
                running?.join()
                val cloudError = withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val email = app.playlistStore.session.first()?.email?.trim().orEmpty()
                    val deviceId = app.playlistStore.deviceId()
                    if (email.isBlank() || deviceId.isBlank()) {
                        "This box is not signed in to the cloud catalog"
                    } else {
                        com.olympus.iptv.playlist.LineupClient(app).refreshCloudCatalog(email, deviceId)
                    }
                }
                if (!cloudError.isNullOrBlank()) {
                    com.olympus.iptv.AppLog.error("Catalog", "Cloud catalog refresh failed: $cloudError")
                    false
                } else {
                    withContext(kotlinx.coroutines.Dispatchers.IO) {
                        val prefs = app.getSharedPreferences("olympus_cloud_stamps", android.content.Context.MODE_PRIVATE)
                        prefs.edit()
                            .remove("${saved.id}:${com.olympus.iptv.playlist.CatalogDb.LIVE}")
                            .remove("${saved.id}:${com.olympus.iptv.playlist.CatalogDb.VOD}")
                            .remove("${saved.id}:${com.olympus.iptv.playlist.CatalogDb.SERIES}")
                            .apply()
                    }
                    val loaded = com.olympus.iptv.playlist.CatalogIngest.start(app, saved).await()
                    app.appScope.launch(Dispatchers.IO) {
                        runCatching { app.epgRepository.forceGuide(saved) }
                    }
                    loaded
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                com.olympus.iptv.AppLog.error("Catalog", "Update everything failed", error)
                false
            }
            if (!isActive || isDestroyed) return@launch
            if (ok) {
                val categories = withContext(kotlinx.coroutines.Dispatchers.IO) {
                    app.catalogDb.readCategoriesOnly(saved.id, com.olympus.iptv.playlist.CatalogDb.LIVE)
                }
                val lineup = withContext(kotlinx.coroutines.Dispatchers.IO) {
                    app.playlistStore.lineup(saved.id)
                }
                showCatalog(
                    com.olympus.iptv.playlist.LoadedPlaylist(liveCategories = categories, liveChannels = emptyList()),
                    lineup,
                    openGuide = false
                )
            }
            localDbPull = null
            localDbHold = true
            val dialog = android.app.AlertDialog.Builder(this@startFullCatalogRefresh)
                .setTitle(R.string.settings_force_done_title)
                .setMessage(if (ok) R.string.settings_force_done_body else R.string.settings_force_failed)
                .setCancelable(true)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    localDbHold = false
                    panes.adminOrNull?.localDbBlock?.visibility = View.GONE
                    showAdminPane(panes.ensureAdmin().cardAdminRefreshAll)
                }
                .setOnCancelListener {
                    localDbHold = false
                    panes.adminOrNull?.localDbBlock?.visibility = View.GONE
                }
                .create()
            com.olympus.iptv.ui.DialogChrome.dress(dialog)
            dialog.show()
        }
    }

internal fun BrowseActivity.cancelLocalDbPull() {
        if (localDbHold) return
        localDbPull?.cancel()
        localDbPull = null
        (application as OlympusIptvApp).catalogRefresh?.cancel()
        panes.adminOrNull?.localDbBlock?.visibility = View.GONE
        if (panes.isAdminVisible()) {
            val admin = panes.ensureAdmin()
            val back = if (localDbReturnId == admin.cardAdminRefreshAll.id) {
                admin.cardAdminRefreshAll
            } else {
                admin.cardAdminForce
            }
            back.requestFocus()
        }
    }

internal fun BrowseActivity.runMagicCleanup() {
        val saved = playlist ?: return
        val pad = (24 * resources.displayMetrics.density).toInt()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(android.widget.ProgressBar(this@runMagicCleanup).apply { isIndeterminate = true })
            addView(TextView(this@runMagicCleanup).apply {
                text = getString(R.string.magic_cleanup_running)
                setTextColor(getColor(R.color.text_primary))
                setPadding((16 * resources.displayMetrics.density).toInt(), 0, 0, 0)
            })
        }
        val dialog = AlertDialog.Builder(this)
            .setView(row)
            .setCancelable(false)
            .create()
        com.olympus.iptv.ui.DialogChrome.dress(dialog)
        dialog.show()
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { com.olympus.iptv.data.MagicCleanup.run(application as OlympusIptvApp, saved.id) }.getOrNull()
            }
            if (!isDestroyed) dialog.dismiss()
            if (result == null) return@launch
            activeConfig = withContext(Dispatchers.IO) {
                (application as OlympusIptvApp).playlistStore.lineup(saved.id)
            }
            android.widget.Toast.makeText(
                this@runMagicCleanup,
                getString(R.string.magic_cleanup_done, result.renamed, result.favorites),
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
    }

internal fun BrowseActivity.clockLabel(minuteOfDay: Int): String {
        val hour = (minuteOfDay / 60) % 24
        val minute = minuteOfDay % 60
        val am = hour < 12
        val h12 = when {
            hour == 0 -> 12
            hour > 12 -> hour - 12
            else -> hour
        }
        return String.format("%d:%02d %s", h12, minute, if (am) "AM" else "PM")
    }

internal fun BrowseActivity.toggleAdminQuietHours() {
        lifecycleScope.launch {
            val store = (application as OlympusIptvApp).playlistStore
            val prefs = withContext(Dispatchers.IO) { store.devicePrefs() }
            withContext(Dispatchers.IO) {
                store.saveQuietHours(
                    !prefs.quietHours,
                    prefs.quietStartMinute,
                    prefs.quietEndMinute
                )
            }
            com.olympus.iptv.remind.ReminderClock.arm(screen())
            paintAdminParentalSummary()
        }
    }

internal fun BrowseActivity.cycleAdminQuietSchedule() {
        lifecycleScope.launch {
            val store = (application as OlympusIptvApp).playlistStore
            val prefs = withContext(Dispatchers.IO) { store.devicePrefs() }
            val presets = listOf(
                22 * 60 to 7 * 60,
                23 * 60 to 7 * 60,
                0 to 6 * 60,
                21 * 60 to 8 * 60
            )
            val index = presets.indexOfFirst {
                it.first == prefs.quietStartMinute && it.second == prefs.quietEndMinute
            }
            val next = presets[(index + 1).coerceAtLeast(0) % presets.size]
            withContext(Dispatchers.IO) {
                store.saveQuietHours(prefs.quietHours || true, next.first, next.second)
            }
            com.olympus.iptv.remind.ReminderClock.arm(screen())
            paintAdminParentalSummary()
        }
    }

internal fun BrowseActivity.openBackupShortcut() {
        Haptics.tick(panes.adminBackupLink)
        showDevicePane()
        Toast.makeText(this, R.string.admin_backup_detail, Toast.LENGTH_LONG).show()
    }

internal fun BrowseActivity.openCopyConfigToDevicesDialog() {
        lifecycleScope.launch {
            val store = (application as OlympusIptvApp).playlistStore
            val saved = withContext(Dispatchers.IO) { store.session.first() }
            val email = saved?.email?.trim().orEmpty()
            if (saved == null || email.isEmpty()) {
                Toast.makeText(this@openCopyConfigToDevicesDialog, R.string.copy_config_no_email, Toast.LENGTH_LONG).show()
                return@launch
            }
            Toast.makeText(this@openCopyConfigToDevicesDialog, R.string.copy_config_loading, Toast.LENGTH_SHORT).show()
            val client = com.olympus.iptv.playlist.LineupClient(screen().applicationContext)
            val localDeviceId = withContext(Dispatchers.IO) { store.deviceId() }
            val others = withContext(Dispatchers.IO) {
                runCatching {
                    client.fetchAccountDevices(email, localDeviceId)
                        .filter { !it.id.equals(localDeviceId, ignoreCase = true) }
                }.getOrDefault(emptyList())
            }
            if (isDestroyed || isFinishing) return@launch
            if (others.isEmpty()) {
                Toast.makeText(this@openCopyConfigToDevicesDialog, R.string.copy_config_no_other_devices, Toast.LENGTH_LONG).show()
                return@launch
            }
            val labels = others.map { dev ->
                val status = if (dev.online) "Online" else "Offline"
                "${dev.name} ($status)"
            }.toTypedArray()
            val checked = BooleanArray(others.size) { false }
            android.app.AlertDialog.Builder(this@openCopyConfigToDevicesDialog)
                .setTitle(R.string.copy_config_title)
                .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                    checked[which] = isChecked
                }
                .setPositiveButton(R.string.copy_config_confirm) { _, _ ->
                    val targetIds = others.indices.filter { checked[it] }.map { others[it].id }
                    if (targetIds.isEmpty()) {
                        Toast.makeText(this@openCopyConfigToDevicesDialog, R.string.copy_config_select_one, Toast.LENGTH_SHORT).show()
                        return@setPositiveButton
                    }
                    lifecycleScope.launch {
                        val copied = withContext(Dispatchers.IO) {
                            runCatching {
                                val localLineup = store.lineup(saved.id)
                                client.cloneConfigToDevices(email, localDeviceId, targetIds, localLineup)
                            }.getOrDefault(emptyList())
                        }
                        if (isDestroyed || isFinishing) return@launch
                        if (copied.isNotEmpty()) {
                            Toast.makeText(
                                this@openCopyConfigToDevicesDialog,
                                getString(R.string.copy_config_done, copied.size),
                                Toast.LENGTH_LONG
                            ).show()
                        } else {
                            Toast.makeText(this@openCopyConfigToDevicesDialog, R.string.copy_config_failed, Toast.LENGTH_LONG).show()
                        }
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

internal fun BrowseActivity.offerVpnConsent() {
        if (!AppTunnel.needsConsent || isDestroyed) return
        val consent = android.net.VpnService.prepare(this)
        AppTunnel.needsConsent = false
        if (consent != null) vpnConsent.launch(consent) else AppTunnel.connect(this)
    }

internal fun BrowseActivity.visibleFocusId(): String? {
        val slot = currentFocus?.tag as? ProgramGuideAdapter.Slot
        if (slot != null) return visibleChannels.getOrNull(slot.row)?.id
        val focus = currentFocus ?: return null
        val index = binding.channelList.findContainingViewHolder(focus)?.bindingAdapterPosition ?: -1
        return visibleChannels.getOrNull(index)?.id
    }

internal fun BrowseActivity.alignGuideToSystemClock() {
        if (!guideReady() || !viewReady()) return
        if (section != GuideSection.TV || binding.programPane.visibility != View.VISIBLE) {
            styleGuideHeader()
            return
        }
        val now = com.olympus.iptv.playlist.EpgUtils.now()
        val start = GuideMetrics.start(now, halfHourMs)
        programAdapter.setWindow(start, GuideMetrics.end(start))
        programAdapter.scrollX = 0
        if (visibleChannels.isNotEmpty()) programAdapter.submit(visibleChannels)
        binding.programHeader.removeAllViews()
        buildProgramHeader()
        scrollProgramGuide(0)
        styleGuideHeader()
    }

internal fun BrowseActivity.sectionKey(sectionNow: GuideSection): String = when (sectionNow) {
        GuideSection.TV -> "live"
        GuideSection.MOVIES -> "vod"
        GuideSection.SHOWS -> "series"
    }

internal fun BrowseActivity.entrySection(entry: WatchEntry): String {
        val raw = entry.section?.trim().orEmpty()
        return if (raw.isEmpty()) "live" else raw
    }

internal fun BrowseActivity.focusIsIn(root: View): Boolean {
        var current = currentFocus
        while (current != null) {
            if (current === root) return true
            current = current.parent as? View
        }
        return false
    }

internal fun BrowseActivity.showPhoneMenu() {
        val popup = android.widget.PopupMenu(this, binding.mobileMenu)
        popup.menu.add(0, 1, 0, R.string.search)
        popup.menu.add(0, 11, 1, R.string.nav_sports)
        popup.menu.add(0, 2, 2, R.string.nav_tv)
        popup.menu.add(0, 3, 3, R.string.vod)
        popup.menu.add(0, 4, 4, R.string.nav_shows)
        popup.menu.add(0, 14, 5, R.string.nav_fresh)
        popup.menu.add(0, 12, 6, R.string.nav_music)
        popup.menu.add(0, 13, 6, R.string.nav_sources)
        popup.menu.add(0, 6, 7, R.string.nav_recordings)
        popup.menu.add(0, 7, 9, R.string.nav_queue)
        popup.menu.add(0, 8, 10, R.string.nav_reminders)
        popup.menu.add(0, 9, 11, R.string.nav_admin)
        popup.menu.add(0, 10, 12, R.string.nav_about)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> openSearch()
                2 -> openSection(GuideSection.TV)
                3 -> openSection(GuideSection.MOVIES)
                4 -> openSection(GuideSection.SHOWS)
                14 -> openFreshBrowse()
                11 -> startActivity(com.olympus.iptv.sources.HubActivity.intent(this, com.olympus.iptv.sources.HubActivity.MODE_SPORTS, playlist?.id))
                12 -> startActivity(com.olympus.iptv.sources.HubActivity.intent(this, com.olympus.iptv.sources.HubActivity.MODE_MUSIC, playlist?.id))
                13 -> startActivity(com.olympus.iptv.sources.HubActivity.intent(this, com.olympus.iptv.sources.HubActivity.MODE_SOURCES, playlist?.id))
                6 -> playlist?.let { startActivity(com.olympus.iptv.record.RecordActivity.intent(this, it.id)) }
                7 -> playlist?.let { startActivity(LibraryActivity.intent(this, it.id, tab = 0)) }
                8 -> playlist?.let { startActivity(LibraryActivity.intent(this, it.id, tab = 2)) }
                9 -> showAdminPane()
                10 -> showAboutPane()
            }
            true
        }
        popup.show()
    }

internal fun BrowseActivity.setupMobileChrome() {
        if (railBrowse()) {
            binding.mobileTopBar.visibility = View.GONE
            binding.mobileBottomTabs.visibility = View.GONE
            return
        }
        binding.mobileTopBar.visibility = View.VISIBLE
        binding.mobileBottomTabs.visibility = View.GONE
        binding.mobileSectionRow.visibility = View.GONE
        binding.mobileMenu.setOnClickListener { showPhoneMenu() }
        binding.mobileBack.setOnClickListener { onMobileBack() }
        binding.mobileTitle.setOnClickListener {  }
        binding.mobileAdmin.setOnClickListener { showAdminPane() }
        binding.mobileAbout.setOnClickListener { showAboutPane() }
        binding.mobileSearch.setOnClickListener { openSearch() }
        binding.mobileCast.setOnClickListener {
            val playing = focusedChannel ?: (application as OlympusIptvApp).lastPlayed
            com.olympus.iptv.ui.cast.CastBridge.showChooser(this, playing)
        }
        if (com.olympus.iptv.ui.DeviceForm.isCompact(this)) {
            binding.mobileAdmin.visibility = View.GONE
            binding.mobileAbout.visibility = View.GONE
        }
        binding.groupsSearch.visibility = View.VISIBLE
        binding.groupsSearch.setOnClickListener { openSearch() }
        binding.groupsFilter.visibility = View.VISIBLE
        binding.groupsFilter.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val text = s?.toString().orEmpty()
                categoryAdapter.setFilter(text)
                binding.groupsFilter.setCompoundDrawablesRelativeWithIntrinsicBounds(
                    0, 0, if (text.isNotEmpty()) android.R.drawable.ic_menu_close_clear_cancel else 0, 0
                )
            }
        })
        binding.groupsFilter.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_UP && !binding.groupsFilter.text.isNullOrEmpty()) {
                val endDrawable = binding.groupsFilter.compoundDrawablesRelative[2]
                if (endDrawable != null && event.rawX >= (binding.groupsFilter.right - endDrawable.bounds.width() - binding.groupsFilter.paddingEnd)) {
                    binding.groupsFilter.setText("")
                    return@setOnTouchListener true
                }
            }
            false
        }
        binding.nowPlayingResume.setOnClickListener { resumeNowPlaying() }
        binding.nowPlayingBar.setOnClickListener { resumeNowPlaying() }
        binding.groupsRefresh.isEnabled = true
        binding.groupsRefresh.setColorSchemeResources(R.color.accent)
        binding.groupsRefresh.setProgressBackgroundColorSchemeResource(R.color.bg_elevated)
        binding.groupsRefresh.setOnRefreshListener {
            Haptics.tick(binding.groupsRefresh)
            refreshPlaylist(quiet = true)
        }
        if (!com.olympus.iptv.ui.DeviceForm.isTelevision(this)) {
            binding.channelRefresh.isEnabled = true
            binding.channelRefresh.setColorSchemeResources(R.color.accent)
            binding.channelRefresh.setProgressBackgroundColorSchemeResource(R.color.bg_elevated)
            binding.channelRefresh.setOnRefreshListener {
                Haptics.tick(binding.channelRefresh)
                refreshPlaylist(quiet = true)
            }
        }
        paintNowPlayingBar()
        val openLive = View.OnClickListener { openSection(GuideSection.TV) }
        val openMovies = View.OnClickListener { openSection(GuideSection.MOVIES) }
        val openShows = View.OnClickListener { openSection(GuideSection.SHOWS) }
        binding.mobileTabLive.setOnClickListener(openLive)
        binding.mobileTabMovies.setOnClickListener(openMovies)
        binding.mobileTabShows.setOnClickListener(openShows)
        binding.bottomTabLive.setOnClickListener(openLive)
        binding.bottomTabMovies.setOnClickListener(openMovies)
        binding.bottomTabShows.setOnClickListener(openShows)
        binding.bottomTabLibrary.setOnClickListener {
            val saved = playlist ?: return@setOnClickListener
            startActivity(LibraryActivity.intent(this, saved.id))
        }
        binding.bottomTabAdmin.setOnClickListener { showAdminPane() }
        paintBottomTabs()
        paintMobileSettingsChips()
    }

internal fun BrowseActivity.paintBottomTabs() {
        if (!touchPrimary || !viewReady()) return
        val settingsOpen = panes.isAdminVisible() ||
            panes.isAboutVisible()
        binding.bottomTabLive.isSelected = !settingsOpen && section == GuideSection.TV
        binding.bottomTabMovies.isSelected = !settingsOpen && section == GuideSection.MOVIES
        binding.bottomTabShows.isSelected = !settingsOpen && section == GuideSection.SHOWS
        binding.bottomTabLive.setTextColor(
            getColor(
                if (!settingsOpen && section == GuideSection.TV) R.color.accent else R.color.text_primary
            )
        )
        binding.bottomTabMovies.setTextColor(
            getColor(
                if (!settingsOpen && section == GuideSection.MOVIES) R.color.accent else R.color.text_primary
            )
        )
        binding.bottomTabShows.setTextColor(
            getColor(
                if (!settingsOpen && section == GuideSection.SHOWS) R.color.accent else R.color.text_primary
            )
        )
        val adminOpen = panes.isAdminVisible()
        binding.bottomTabAdmin.isSelected = adminOpen
        binding.bottomTabAdmin.setTextColor(
            getColor(if (adminOpen) R.color.accent else R.color.text_primary)
        )
        binding.bottomTabLibrary.setTextColor(getColor(R.color.text_primary))
    }

internal fun BrowseActivity.paintMobileSettingsChips() {
        if (!touchPrimary || !viewReady()) return
        val adminOpen = panes.isAdminVisible()
        val aboutOpen = panes.isAboutVisible()
        binding.mobileAdmin.isSelected = adminOpen
        binding.mobileAbout.isSelected = aboutOpen
        binding.mobileAdmin.setTextColor(
            getColor(if (adminOpen) R.color.accent else R.color.text_primary)
        )
        binding.mobileAbout.setTextColor(
            getColor(if (aboutOpen) R.color.accent else R.color.text_primary)
        )
    }

internal fun BrowseActivity.onMobileBack() {
        when {
            binding.groupPinWrong.visibility == View.VISIBLE -> dismissWrongPinToGroups()
            binding.groupPin.visibility == View.VISIBLE -> cancelGroupPinToGroups()
            guideMenu == GuideMenu.CHANNELS || guideMenu == GuideMenu.PROGRAMS -> {
                rememberGroupScroll()
                showMenu(GuideMenu.GROUPS)
                armGroupFocus()
                focusGroups()
            }
            settingsChildCard() != null -> showAdminPane(settingsChildCard() ?: panes.cardAdminRefresh)
            browseToolHost.isToolVisible() -> goBackOneScreen()
            panes.isAdminVisible() || panes.isAboutVisible() -> openSection(section)
            touchPrimary && com.olympus.iptv.ui.DeviceForm.isCompact(this) -> moveTaskToBack(true)
            else -> Unit
        }
    }

internal fun BrowseActivity.showMenu(next: GuideMenu) {
        if (next == GuideMenu.PROGRAMS && section != GuideSection.TV) return
        if (next == guideMenu) return
        if ((guideMenu == GuideMenu.CHANNELS || guideMenu == GuideMenu.PROGRAMS) &&
            next == GuideMenu.GROUPS
        ) {
            rememberGroupScroll()
        }
        previousMenu = guideMenu
        guideMenu = next
        val guideUp = binding.groupColumn.visibility == View.VISIBLE ||
            binding.contentColumn.visibility == View.VISIBLE ||
            binding.programPane.visibility == View.VISIBLE
        if (guideUp) applyGuideColumns()
    }

internal fun BrowseActivity.setNavExpanded(expanded: Boolean) {
        if (expanded != navExpanded) {
            navExpanded = expanded
            val items = listOf(
                binding.btnSearch,
                binding.tabLive,
                binding.tabVod,
                binding.tabShows,
                binding.navFresh,
                binding.tabSports,
                binding.tabMusic,
                binding.btnSources,
                binding.btnRecord,
                binding.btnAdmin,
                binding.btnAbout
            )
            for (view in items) {
                if (view.id !in navLabels) navLabels[view.id] = view.text
                view.text = if (expanded) navLabels[view.id] else ""
            }
            binding.playlistTitle.visibility = if (expanded) View.VISIBLE else View.GONE
        }
        if (!expanded) {
            val params = binding.navRail.layoutParams
            val width = (72 * resources.displayMetrics.density).toInt()
            if (params.width != width) {
                params.width = width
                binding.navRail.layoutParams = params
            }
            return
        }
        tightenNavRail()
    }

internal fun BrowseActivity.syncGroupPills() {
        val row = binding.groupPillRow
        val categories = categoryAdapter.categories()
        val same = row.childCount == categories.size && categories.indices.all { index ->
            row.getChildAt(index).tag == categories[index].id
        }
        if (!same) {
            row.removeAllViews()
            val density = resources.displayMetrics.density
            val padH = (14 * density).toInt()
            val padV = (8 * density).toInt()
            val gap = (8 * density).toInt()
            for (category in categories) {
                val selected = category.id == selectedCategoryId
                row.addView(TextView(this).apply {
                    tag = category.id
                    text = com.olympus.iptv.data.NameImages.strip(category.name)
                    textSize = 13f
                    isFocusable = false
                    isSelected = selected
                    setPadding(padH, padV, padH, padV)
                    setTextColor(getColor(if (selected) R.color.accent else R.color.text_primary))
                    setBackgroundResource(R.drawable.bg_chip)
                    minHeight = (48 * density).toInt()
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setOnClickListener {
                        val picked = categoryAdapter.categories().firstOrNull { it.id == tag }
                        if (picked != null) selectCategory(picked, true)
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = gap }
                })
            }
        } else {
            for (index in categories.indices) {
                val pill = row.getChildAt(index) as TextView
                val selected = categories[index].id == selectedCategoryId
                pill.isSelected = selected
                pill.setTextColor(getColor(if (selected) R.color.accent else R.color.text_primary))
            }
        }
        val selectedIndex = categories.indexOfFirst { it.id == selectedCategoryId }
        if (selectedIndex >= 0) {
            row.getChildAt(selectedIndex)?.let { child ->
                binding.groupPills.post { binding.groupPills.smoothScrollTo(child.left, 0) }
            }
        }
    }

internal fun BrowseActivity.focusOpenedGuide() {
        if (!landOnOpened) return
        if (channelsStamp != openStamp) {
            retryOpenedFocus()
            return
        }
        if (visibleChannels.isEmpty()) {
            val libraryLoading = pageLoading ||
                (section != GuideSection.TV && (moviesPending || showsPending)) ||
                (section == GuideSection.TV && !favoritesLoaded)
            if (libraryLoading || openFocusTries < 80) {
                retryOpenedFocus()
                return
            }
            landOnOpened = false
            openFocusTries = 0
            return
        }
        if (section == GuideSection.TV && touchPrimary && !railBrowse()) {
            if (binding.contentColumn.visibility != View.VISIBLE) {
                retryOpenedFocus()
                return
            }
            if (titleFocusHeld()) {
                landOnOpened = false
                openFocusTries = 0
                return
            }
            focusFirstTitle()
            return
        }
        if (section == GuideSection.TV && binding.programPane.visibility != View.VISIBLE) {
            retryOpenedFocus()
            return
        }
        if (section != GuideSection.TV && binding.contentColumn.visibility != View.VISIBLE) {
            retryOpenedFocus()
            return
        }
        if (section == GuideSection.TV) {
            if (programAdapter.itemCount == 0) {
                retryOpenedFocus()
                return
            }
            if (programFocusHeld()) {
                landOnOpened = false
                openFocusTries = 0
                return
            }
            if (waitingOnGuide()) return
            focusCurrentProgram(0)
            return
        }
        if (titleFocusHeld()) {
            landOnOpened = false
            openFocusTries = 0
            return
        }
        focusFirstTitle()
    }

internal fun BrowseActivity.retryOpenedFocus() {
        if (!landOnOpened) return
        if (openFocusTries >= 80) {
            landOnOpened = false
            openFocusTries = 0
            return
        }
        openFocusTries += 1
        focusHandler.postDelayed({ focusOpenedGuide() }, 40L)
    }

internal fun BrowseActivity.focusCurrentProgram(row: Int) {
        binding.programList.post {
            val count = programAdapter.itemCount
            if (count == 0) {
                if (landOnOpened && openFocusTries < 40) {
                    openFocusTries++
                    focusCurrentProgram(row)
                }
                return@post
            }
            val safe = row.coerceIn(0, count - 1)
            val channel = visibleChannels.getOrNull(safe) ?: return@post
            val now = com.olympus.iptv.playlist.EpgUtils.now()
            val start = GuideMetrics.start(now, halfHourMs)
            programAdapter.scrollX = 0
            if (programAdapter.setWindow(start, GuideMetrics.end(start))) {
                buildProgramHeader()
            }
            scrollProgramGuide(0)
            syncProgramRowHeight()
            focusProgram(safe, programAdapter.columnAt(channel, now))
        }
    }

internal fun BrowseActivity.guideFocusTime(slot: ProgramGuideAdapter.Slot): Long {
        val now = com.olympus.iptv.playlist.EpgUtils.now()
        val channel = visibleChannels.getOrNull(slot.row) ?: return now
        val program = programAdapter.programAt(channel.id, slot.column) ?: return now
        if (now >= program.startMillis && now < program.endMillis) return now
        val atScroll = if (programAdapter.slotPx > 0) {
            programAdapter.windowStart +
                (programAdapter.scrollX.toLong() * halfHourMs / programAdapter.slotPx)
        } else {
            programAdapter.windowStart
        }
        if (atScroll >= program.startMillis && atScroll < program.endMillis) return atScroll
        return program.startMillis.coerceIn(
            programAdapter.windowStart,
            (programAdapter.windowEnd - 1L).coerceAtLeast(programAdapter.windowStart)
        )
    }

internal fun BrowseActivity.focusProgramAtTime(row: Int, time: Long) {
        val count = programAdapter.itemCount
        if (count == 0) return
        if (row < 0) {
            val channel = visibleChannels.firstOrNull() ?: return
            focusProgram(0, programAdapter.columnAt(channel, time))
            return
        }
        if (row >= count) {
            if (channelHasMore()) {
                pendingChannelFocus = count
                pendingGuideFocus = true
                loadGroupPage(reset = false)
            } else {
                val last = count - 1
                val channel = visibleChannels.getOrNull(last) ?: return
                focusProgram(last, programAdapter.columnAt(channel, time))
            }
            return
        }
        if (channelHasMore() && row >= count - pagePrefetchRemain(selectedCategoryId)) {
            loadGroupPage(reset = false)
        }
        val channel = visibleChannels.getOrNull(row) ?: return
        focusProgram(row, programAdapter.columnAt(channel, time))
    }

internal fun BrowseActivity.focusOnGuideRow(): Boolean =
        focusIsIn(binding.channelList) || focusIsIn(binding.programPane)

internal fun BrowseActivity.focusedCategory(): Category? {
        val item = binding.categoryList.findContainingItemView(currentFocus ?: return null) ?: return null
        val pos = binding.categoryList.getChildAdapterPosition(item)
        return categoryAdapter.categories().getOrNull(pos)
    }

internal fun BrowseActivity.scheduleGuideFocusRestore(action: () -> Unit) {
        guideFocusRestore?.let { focusHandler.removeCallbacks(it) }
        val next = Runnable { guideFocusRestore = null; action() }
        guideFocusRestore = next
        focusHandler.postDelayed(next, 48L)
    }

internal fun BrowseActivity.programFocusHeld(): Boolean {
        val slot = currentFocus?.tag as? ProgramGuideAdapter.Slot ?: return false
        if (slot.row != 0 || !focusIsIn(binding.programPane)) return false
        val channel = visibleChannels.getOrNull(0) ?: return false
        if (programAdapter.programsFor(channel.id) == null) return false
        return slot.column == programAdapter.columnAt(channel, com.olympus.iptv.playlist.EpgUtils.now())
    }

internal fun BrowseActivity.focusProgram(row: Int, column: Int, attempts: Int = 8) {
        val count = programAdapter.itemCount
        if (count == 0) return
        val safeRow = row.coerceIn(0, count - 1)
        guideScrollSync = true
        val programs = binding.programList.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager
        val first = programs?.findFirstVisibleItemPosition() ?: -1
        val last = programs?.findLastVisibleItemPosition() ?: -1
        if (first < 0 || safeRow < first || safeRow > last) {
            scrollGuideTogether(safeRow)
        } else {
            val child = programs?.findViewByPosition(safeRow)
            if (child != null && (child.top < binding.programList.paddingTop ||
                    child.bottom > binding.programList.height - binding.programList.paddingBottom)
            ) {
                scrollGuideTogether(safeRow, child.top.coerceAtLeast(0))
            }
        }
        binding.programList.post {
            guideScrollSync = false
            lockGuideRows(force = true)
            val track = binding.programList.findViewHolderForAdapterPosition(safeRow)
                ?.itemView as? ProgramRowView
            if (track == null || track.columnCount == 0) {
                if (attempts > 0) binding.programList.post { focusProgram(safeRow, column, attempts - 1) }
                return@post
            }
            if (!track.focusColumn(column) || !track.hasFocus()) {
                if (attempts > 0) binding.programList.post { focusProgram(safeRow, column, attempts - 1) }
                return@post
            }
            val channel = visibleChannels.getOrNull(safeRow)
            val listed = channel != null && programAdapter.programsFor(channel.id) != null
            if (landOnOpened && channelsStamp == openStamp && listed && safeRow == 0) {
                landOnOpened = false
                openFocusTries = 0
            } else if (!landOnOpened) {
                openFocusTries = 0
            }
        }
    }

internal fun BrowseActivity.focusRowAt(list: androidx.recyclerview.widget.RecyclerView, index: Int, focusId: Int) {
        if (index < 0) return
        if (list === binding.channelList || list === binding.programList) {
            scrollGuideTogether(index)
        } else {
            list.scrollToPosition(index)
        }
        list.post {
            if (list === binding.channelList) lockGuideRows(force = true)
            if (list === binding.programList) lockGuideRows(force = true)
            val row = list.findViewHolderForAdapterPosition(index)?.itemView
            if (row == null) {
                list.post { focusRow(list.findViewHolderForAdapterPosition(index)?.itemView, focusId) }
            } else {
                focusRow(row, focusId)
            }
        }
    }

internal fun BrowseActivity.focusRow(row: View?, focusId: Int) {
        if (row == null) return
        val same = if (focusId != View.NO_ID) row.findViewById<View>(focusId) else null
        val play = row.findViewById<View>(R.id.playTarget)
        val target = listOf(same, play, row).firstOrNull { it != null && it.isShown && it.isFocusable }
        target?.requestFocus()
    }

internal fun BrowseActivity.navItems(): List<View> = listOf(
        binding.btnSearch,
        binding.tabSports,
        binding.tabLive,
        binding.tabVod,
        binding.tabShows,
        binding.navFresh,
        binding.tabMusic,
        binding.btnSources,
        binding.btnRecord,
        binding.navQueue,
        binding.navRemind,
        binding.btnAdmin
    )

internal fun BrowseActivity.focusNav(direction: Int) {
        val items = navItems().filter { it.visibility == View.VISIBLE && it.isFocusable }
        val index = items.indexOf(currentFocus)
        val next = if (index < 0) 0 else index + direction
        if (next in items.indices) items[next].requestFocus()
    }

internal fun BrowseActivity.activateNavItem(item: View) {
        when (item) {
            binding.tabLive -> openSection(GuideSection.TV)
            binding.tabVod -> openSection(GuideSection.MOVIES)
            binding.tabShows -> openSection(GuideSection.SHOWS)
            binding.navFresh -> openFreshBrowse()
            binding.tabSports -> startActivity(com.olympus.iptv.sources.HubActivity.intent(this, com.olympus.iptv.sources.HubActivity.MODE_SPORTS, playlist?.id))
            binding.tabMusic -> startActivity(com.olympus.iptv.sources.HubActivity.intent(this, com.olympus.iptv.sources.HubActivity.MODE_MUSIC, playlist?.id))
            binding.btnSources -> startActivity(com.olympus.iptv.sources.HubActivity.intent(this, com.olympus.iptv.sources.HubActivity.MODE_SOURCES, playlist?.id))
            binding.btnSearch -> openSearch()
            binding.btnLibrary -> {
                val saved = playlist ?: return
                startActivity(LibraryActivity.intent(this, saved.id))
            }
            binding.btnRecord -> {
                val saved = playlist ?: return
                startActivity(com.olympus.iptv.record.RecordActivity.intent(this, saved.id))
            }
            binding.btnAdmin -> showAdminPane()
            binding.btnAbout -> showAboutPane()
        }
    }

internal fun BrowseActivity.watchBrowseWidth() {
        if (!touchPrimary) return
        watchFoldDisplay()
        binding.guideShell.addOnLayoutChangeListener { view, left, _, right, _, _, _, _, _ ->
            val width = right - left
            if (width <= 0 || kotlin.math.abs(width - lastGuideWidth) < 24) return@addOnLayoutChangeListener
            if (lastGuideWidth == 0) {
                lastGuideWidth = width
                return@addOnLayoutChangeListener
            }
            lastGuideWidth = width
            if (guideWidthPosted) return@addOnLayoutChangeListener
            guideWidthPosted = true
            view.post {
                guideWidthPosted = false
                if (!viewReady() || isDestroyed) return@post
                hostOnConfigurationChanged()
            }
        }
    }

internal fun BrowseActivity.watchFoldDisplay() {
        com.olympus.iptv.ui.FormFactorBehavior.attachFoldDisplayWatcher(this) {
            watchFoldDisplayInternal()
        }
    }

private fun BrowseActivity.watchFoldDisplayInternal() {
        if (foldDisplayListener != null) return
        val bounds = if (android.os.Build.VERSION.SDK_INT >= 30) {
            windowManager.currentWindowMetrics.bounds
        } else {
            null
        }
        lastDisplayWidth = bounds?.width() ?: resources.displayMetrics.widthPixels
        lastDisplayHeight = bounds?.height() ?: resources.displayMetrics.heightPixels
        val manager = getSystemService(android.hardware.display.DisplayManager::class.java) ?: return
        val listener = object : android.hardware.display.DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                if (displayId != android.view.Display.DEFAULT_DISPLAY || isDestroyed) return

                val nowBounds = if (android.os.Build.VERSION.SDK_INT >= 30) {
                    windowManager.currentWindowMetrics.bounds
                } else {
                    null
                }
                val w = nowBounds?.width() ?: resources.displayMetrics.widthPixels
                val h = nowBounds?.height() ?: resources.displayMetrics.heightPixels
                val maxW = if (android.os.Build.VERSION.SDK_INT >= 30) {
                    windowManager.maximumWindowMetrics.bounds.width()
                } else {
                    w
                }
                val sizeChanged = kotlin.math.abs(w - lastDisplayWidth) >= 24 || kotlin.math.abs(h - lastDisplayHeight) >= 24
                val letterboxed = w > 0 && maxW > w * 5 / 4 && foldRecreateAttempt < 1
                if (!sizeChanged && !letterboxed) return
                binding.root.post {
                    if (!viewReady() || isDestroyed) return@post
                    adoptFoldWindow()
                }
            }
        }
        foldDisplayListener = listener
        manager.registerDisplayListener(listener, android.os.Handler(android.os.Looper.getMainLooper()))
        if (touchPrimary && viewReady()) {
            var lastShellWidth = binding.guideShell.width
            binding.guideShell.addOnLayoutChangeListener { v, left, _, right, _, oldLeft, _, oldRight, _ ->
                val newW = right - left
                val oldW = oldRight - oldLeft
                if (newW > 0 && (kotlin.math.abs(newW - oldW) >= 24 || kotlin.math.abs(newW - lastShellWidth) >= 24)) {
                    lastShellWidth = newW
                    v.post {
                        if (!viewReady() || isDestroyed) return@post
                        relayoutBrowseGrids(onlyIfChanged = false)
                    }
                }
            }
        }
    }

internal fun BrowseActivity.adoptFoldWindow() {
        if (!touchPrimary || !viewReady() || isDestroyed) return
        val bounds = if (android.os.Build.VERSION.SDK_INT >= 30) {
            windowManager.currentWindowMetrics.bounds
        } else {
            null
        }
        val current = bounds?.width() ?: resources.displayMetrics.widthPixels
        val height = bounds?.height() ?: resources.displayMetrics.heightPixels
        val largest = if (android.os.Build.VERSION.SDK_INT >= 30) {
            windowManager.maximumWindowMetrics.bounds.width()
        } else {
            current
        }
        if (current > 0 && largest > current * 5 / 4 && foldRecreateAttempt < 1) {
            requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            foldRecreateAttempt += 1
            recreate()
            return
        }
        if (kotlin.math.abs(current - lastDisplayWidth) < 24 && kotlin.math.abs(height - lastDisplayHeight) < 24) {
            return
        }
        lastDisplayWidth = current
        lastDisplayHeight = height
        hostOnConfigurationChanged()
    }

internal fun BrowseActivity.hostOnConfigurationChanged() {
        if (!viewReady()) return
        val phone = touchPrimary && com.olympus.iptv.ui.DeviceForm.isCompact(this)
        if (phone) {
            channelAdapter.guideRowHeight = 0
            if (guideMenu == GuideMenu.PROGRAMS) guideMenu = GuideMenu.CHANNELS
        }
        skipGuideTransition = true
        binding.categoryList.setHasFixedSize(false)
        binding.channelList.setHasFixedSize(false)
        androidx.core.view.ViewCompat.requestApplyInsets(binding.guideShell)
        relayoutBrowseGrids()
        binding.root.post {
            if (!viewReady() || isDestroyed) return@post
            relayoutBrowseGrids(onlyIfChanged = true)
        }
    }

internal fun BrowseActivity.relayoutBrowseGrids(onlyIfChanged: Boolean = false) {
        applyGuideColumns()
        applyChannelLayout()
        val density = resources.displayMetrics.density
        val shell = binding.guideShell.width
        val categoryPx = if (binding.contentColumn.visibility != View.VISIBLE) {
            shell.takeIf { it > 0 } ?: binding.categoryList.width
        } else {
            binding.categoryList.width.takeIf { it > 0 } ?: binding.groupColumn.width
        }
        val channelPx = if (binding.groupColumn.visibility != View.VISIBLE) {
            shell.takeIf { it > 0 } ?: binding.channelList.width
        } else {
            binding.channelList.width.takeIf { it > 0 } ?: binding.contentColumn.width
        }
        val categorySpan = if (categoryPx > 0 && density > 0f) {
            com.olympus.iptv.ui.DeviceForm.categoryColumnsFor((categoryPx / density).toInt())
        } else {
            com.olympus.iptv.ui.DeviceForm.categoryColumns(this)
        }
        val posters = channelAdapter.posterMode || section != GuideSection.TV
        val posterSpan = if (com.olympus.iptv.ui.DeviceForm.isTelevision(this)) {
            5
        } else if (channelPx > 0 && density > 0f) {
            com.olympus.iptv.ui.DeviceForm.posterColumns((channelPx / density).toInt())
        } else {
            com.olympus.iptv.ui.DeviceForm.contentColumns(this)
        }
        val existingCat = binding.categoryList.layoutManager as? androidx.recyclerview.widget.GridLayoutManager
        val catNeedsSwap = existingCat == null || existingCat.spanCount != categorySpan
        val existingChan = binding.channelList.layoutManager
        val chanNeedsSwap = if (posters) {
            existingChan !is androidx.recyclerview.widget.GridLayoutManager || existingChan.spanCount != posterSpan
        } else {
            existingChan == null || existingChan is androidx.recyclerview.widget.GridLayoutManager
        }
        if (onlyIfChanged && !catNeedsSwap && !chanNeedsSwap) return
        if (catNeedsSwap || !onlyIfChanged) {
            val categoryState = binding.categoryList.layoutManager?.onSaveInstanceState()
            binding.categoryList.recycledViewPool.clear()
            binding.categoryList.layoutManager =
                androidx.recyclerview.widget.GridLayoutManager(this, categorySpan)
            binding.categoryList.layoutManager?.onRestoreInstanceState(categoryState)
            if (categoryAdapter.itemCount > 0) {
                categoryAdapter.notifyItemRangeChanged(0, categoryAdapter.itemCount)
            }
            binding.categoryList.requestLayout()
        }
        if (chanNeedsSwap) {
            val channelState = binding.channelList.layoutManager?.onSaveInstanceState()
            binding.channelList.recycledViewPool.clear()
            binding.channelList.layoutManager = if (posters) {
                androidx.recyclerview.widget.GridLayoutManager(this, posterSpan)
            } else {
                androidx.recyclerview.widget.LinearLayoutManager(this)
            }
            binding.channelList.layoutManager?.onRestoreInstanceState(channelState)
            if (channelAdapter.itemCount > 0) {
                channelAdapter.notifyItemRangeChanged(0, channelAdapter.itemCount)
            }
            binding.channelList.requestLayout()
        }
        binding.guideRow.requestLayout()
        if (binding.groupPills.visibility == View.VISIBLE) syncGroupPills()
        paintBottomTabs()
        paintMobileSettingsChips()
    }

internal fun BrowseActivity.sectionButton(): View = when {
        freshBrowse -> binding.navFresh
        section == GuideSection.TV -> binding.tabLive
        section == GuideSection.MOVIES -> binding.tabVod
        else -> binding.tabShows
    }

internal fun BrowseActivity.cardIcon(category: Category): Int = when (category.id) {
        PlaylistLoader.RECENT_ID, PlaylistLoader.CONTINUE_ID, PlaylistLoader.TOP_WATCHED_ID,
        PlaylistLoader.FOR_YOU_ID, PlaylistLoader.LIVE_EVENTS_ID ->
            R.drawable.ic_card_play
        PlaylistLoader.FAVORITES_ID -> R.drawable.ic_star
        PlaylistLoader.ALL_ID -> R.drawable.ic_nav_tv
        else -> R.drawable.ic_card_layers
    }

internal fun BrowseActivity.paintBreadcrumb(leaf: String? = null) {
        if (!viewReady()) return
        val sectionLabel = when {
            panes.isAdminVisible() -> getString(R.string.breadcrumb_admin)
            panes.isAboutVisible() -> getString(R.string.nav_about)
            panes.isDeviceVisible() -> getString(R.string.nav_device)
            panes.isVpnVisible() -> getString(R.string.vpn_card)
            panes.isRefreshVisible() -> getString(R.string.refresh_playlist)
            freshBrowse -> getString(R.string.nav_fresh)
            section == GuideSection.MOVIES -> getString(R.string.vod)
            section == GuideSection.SHOWS -> getString(R.string.nav_shows)
            else -> getString(R.string.breadcrumb_live)
        }
        val tip = leaf?.takeIf { it.isNotBlank() } ?: selectedCategoryName.takeIf { it.isNotBlank() }
        binding.contentTitle.text = if (tip.isNullOrBlank() || tip.equals(sectionLabel, ignoreCase = true)) {
            sectionLabel
        } else {
            "$sectionLabel › $tip"
        }
        binding.contentTitle.setTextColor(getColor(R.color.text_primary))
        binding.contentTitle.textSize = 15f
        binding.contentTitle.setTypeface(null, android.graphics.Typeface.BOLD)
    }

internal fun BrowseActivity.cardDetail(category: Category): String {
        val titles = section != GuideSection.TV
        val base = when (category.id) {
            PlaylistLoader.RECENT_ID -> {
                val wanted = sectionKey(section)
                val count = recentEntries.count { entrySection(it) == wanted }
                if (count > 0) getString(R.string.recent_count, count) else getString(R.string.recent_card)
            }
            PlaylistLoader.CONTINUE_ID -> {
                val wanted = sectionKey(section)
                val count = recentEntries.count { entrySection(it) == wanted && it.canResume() }
                if (count > 0) getString(R.string.continue_count, count) else getString(R.string.continue_card)
            }
            PlaylistLoader.TOP_WATCHED_ID -> getString(R.string.top_watched_card)
            PlaylistLoader.FOR_YOU_ID -> getString(R.string.for_you_detail)
            PlaylistLoader.LIVE_EVENTS_ID -> "All live sports & events airing now"
            PlaylistLoader.FAVORITES_ID -> {
                val label = if (titles) R.string.group_titles else R.string.group_channels
                getString(label, favoriteChannelCount())
            }
            PlaylistLoader.FRESH_MOVIES_ID, PlaylistLoader.FRESH_SHOWS_ID -> {
                val count = groupCounts[category.id]
                if (count == null || count <= 0) getString(R.string.fresh_in_library)
                else getString(R.string.group_titles, count)
            }
            else -> {
                val count = groupCounts[category.id]
                if (count == null || count <= 0) ""
                else {
                    val label = if (titles) R.string.group_titles else R.string.group_channels
                    getString(label, count)
                }
            }
        }
        val now = nowPlayingLine(category)
        val withNow = if (now.isBlank()) base else if (base.isBlank()) now else "$base\n$now"
        if (!GroupLock.locked(activeConfig, category.id)) return withNow
        val locked = getString(R.string.group_locked)
        return if (withNow.isBlank()) locked else "$withNow · $locked"
    }

internal fun BrowseActivity.nowPlayingLine(category: Category): String {
        if (section != GuideSection.TV) return ""
        val ids = if (category.id == PlaylistLoader.FAVORITES_ID) {
            favoriteSampleIds().take(8)
        } else {
            groupSampleIds[category.id].orEmpty()
        }
        return GroupNow.line(ids) { id ->
            val channel = visibleChannels.firstOrNull { it.id == id }
            val cached = epgCache[id]?.now
            when {
                cached != null && channel != null ->
                    com.olympus.iptv.playlist.TwentyFourSeven.displayTitle(
                        channel,
                        cached.guideTitle.ifBlank { cached.title }
                    )
                cached != null -> cached.title
                channel != null ->
                    com.olympus.iptv.playlist.TwentyFourSeven.fallbackProgram(
                        channel.name,
                        channel.groupTitle
                    )?.title
                else -> null
            }
        }
    }

internal fun BrowseActivity.warmGroupNow(categories: List<Category>) {
        if (section != GuideSection.TV) return
        val savedId = playlist?.id ?: return
        val now = android.os.SystemClock.uptimeMillis()
        if (now - groupNowAt < 20_000L && groupSampleIds.isNotEmpty()) {
            categoryAdapter.refreshDetails()
            return
        }
        groupNowAt = now
        val wanted = categories.filter { category ->
            category.id != PlaylistLoader.ALL_ID &&
                category.id != PlaylistLoader.RECENT_ID &&
                category.id != PlaylistLoader.CONTINUE_ID &&
                category.id != PlaylistLoader.FOR_YOU_ID &&
                category.id != PlaylistLoader.TOP_WATCHED_ID
        }.take(6)
        groupNowJob?.cancel()
        val favorites = if (wanted.any { it.id == PlaylistLoader.FAVORITES_ID }) {
            favoriteSampleIds().take(8)
        } else {
            emptyList()
        }
        groupNowJob = lifecycleScope.launch(Dispatchers.IO) {
            val db = (application as OlympusIptvApp).catalogDb
            val samples = HashMap<String, List<String>>()
            val loaded = HashMap<String, com.olympus.iptv.data.EpgNowNext>()
            for (category in wanted) {
                val ids = if (category.id == PlaylistLoader.FAVORITES_ID) {
                    favorites
                } else {
                    runCatching { db.sampleChannelIds(savedId, category.id, 6) }.getOrDefault(emptyList())
                }
                samples[category.id] = ids
                for (id in ids) {
                    if (epgCache.containsKey(id) || loaded.containsKey(id)) continue
                    val row = runCatching { db.readEpg(savedId, id) }.getOrNull() ?: continue
                    loaded[id] = com.olympus.iptv.playlist.EpgUtils.nowNext(row.second)
                }
            }
            withContext(Dispatchers.Main) {
                if (isDestroyed) return@withContext
                groupSampleIds.putAll(samples)
                loaded.forEach { (id, epg) -> rememberEpg(id, epg) }
                categoryAdapter.refreshDetails()
            }
        }
    }

internal fun BrowseActivity.favoriteSection(sectionNow: GuideSection): String = when (sectionNow) {
        GuideSection.TV -> Favorites.LIVE
        GuideSection.MOVIES -> Favorites.VOD
        GuideSection.SHOWS -> Favorites.SERIES
    }

internal fun BrowseActivity.favoriteSampleIds(): List<String> {
        val prefix = favoriteSection(section) + ":"
        val ids = LinkedHashSet<String>()
        for (key in favoriteOrder + favoriteIds) {
            if (key.startsWith(prefix)) ids.add(key.substringAfter(':'))
            else if (':' !in key && section == GuideSection.TV) ids.add(key)
        }
        if (section == GuideSection.TV) {
            val savedId = playlist?.id
            if (!savedId.isNullOrBlank()) {
                for (channel in (application as OlympusIptvApp).catalogDb.readDispatcharrFavorites(savedId)) {
                    ids.add(channel.id)
                }
            }
        }
        return ids.toList()
    }

internal fun BrowseActivity.favoriteChannelCount(): Int = favoriteSampleIds().size

internal fun BrowseActivity.setupGroupGenreChips() {
    val container = binding.groupGenreChips
    container.removeAllViews()
    val density = resources.displayMetrics.density
    val padH = (14 * density).toInt()
    val padV = (6 * density).toInt()
    val gap = (8 * density).toInt()
    val filters = CategoryAdapter.GenreFilter.values()
    filters.forEachIndexed { idx, genre ->
        val chip = TextView(this).apply {
            tag = genre
            text = genre.label
            textSize = 13f
            isFocusable = true
            isFocusableInTouchMode = !touchPrimary
            isClickable = true
            gravity = Gravity.CENTER
            setPadding(padH, padV, padH, padV)
            setBackgroundResource(R.drawable.bg_chip)
            minHeight = (36 * density).toInt()
            setOnClickListener {
                if (touchPrimary) Haptics.tick(this)
                categoryAdapter.setGenreFilter(genre)
                paintGroupGenreChips()
                binding.categoryList.scrollToPosition(0)
            }
            setOnKeyListener { _, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        focusGroups()
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        when {
                            binding.homeContinue.visibility == View.VISIBLE -> binding.homeContinuePlay.requestFocus()
                            binding.shortcutRow.visibility == View.VISIBLE -> binding.btnFavoritesSetup.requestFocus()
                        }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (idx == 0) {
                            sectionButton().requestFocus()
                            true
                        } else {
                            false
                        }
                    }
                    else -> false
                }
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = gap }
        }
        container.addView(chip)
    }
    paintGroupGenreChips()
}

internal fun BrowseActivity.paintGroupGenreChips() {
    if (!viewReady()) return
    val active = categoryAdapter.currentGenreFilter()
    val container = binding.groupGenreChips
    for (i in 0 until container.childCount) {
        val chip = container.getChildAt(i) as? TextView ?: continue
        val genre = chip.tag as? CategoryAdapter.GenreFilter ?: continue
        val selected = genre == active
        chip.isSelected = selected
        chip.setTextColor(getColor(if (selected) R.color.accent else R.color.text_primary))
        chip.setTypeface(null, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
    }
}
