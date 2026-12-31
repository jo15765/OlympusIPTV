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
import kotlinx.coroutines.withTimeoutOrNull
import java.text.NumberFormat

internal fun BrowseActivity.refreshUnhealthy() {
        val savedId = playlist?.id ?: return
        lifecycleScope.launch {
            val ids = withContext(Dispatchers.IO) {
                (application as OlympusIptvApp).catalogDb.deadChannelIds(savedId)
            }
            if (isDestroyed) return@launch
            unhealthyIds.clear()
            unhealthyIds.addAll(ids)
            if (channelAdapter.itemCount > 0) {
                channelAdapter.notifyItemRangeChanged(0, channelAdapter.itemCount)
            }
        }
    }

internal fun BrowseActivity.hasReadyEpg(channelId: String): Boolean =
        epgCache[channelId]?.hasReadyListing() == true

internal fun BrowseActivity.rememberEpg(channelId: String, epg: EpgNowNext) {
        if (!epg.hasReadyListing()) return
        epgCache[channelId] = epg
        epgRecent.remove(channelId)
        epgRecent.addLast(channelId)
        if (!categoryAdapter.textOnly &&
            section == GuideSection.TV &&
            groupSampleIds.values.any { channelId in it }
        ) {
            categoryAdapter.refreshDetails()
        }
        if (epgCache.size <= EPG_CACHE_CAP) return
        val protect = HashSet<String>()
        for (channel in onScreenChannels()) protect.add(channel.id)
        focusedChannel?.id?.let { protect.add(it) }
        var kept = 0
        while (epgCache.size > EPG_CACHE_CAP && epgRecent.isNotEmpty() && kept < epgRecent.size) {
            val oldest = epgRecent.removeFirst()
            if (oldest in protect && epgCache.containsKey(oldest)) {
                epgRecent.addLast(oldest)
                kept += 1
                continue
            }
            kept = 0
            epgCache.remove(oldest)
        }
    }

internal fun BrowseActivity.wireLazyPanes() {
        panes.onAdminInflated = { admin ->
            if (touchPrimary) {
                listOf(
                    admin.cardAdminRefresh, admin.cardAdminWeb, admin.cardAdminEpg, admin.cardAdminVpn,
                    admin.cardAdminAbout, admin.cardAdminFavorites, admin.cardAdminParental, admin.cardAdminSetup
                ).forEach { card -> card.isFocusableInTouchMode = false }
            }
            admin.cardAdminRefresh.setOnClickListener {
                if (playlist == null) return@setOnClickListener
                showRefreshPane()
            }
            admin.cardAdminWeb.setOnClickListener { showDevicePane() }
            admin.cardAdminEpg.setOnClickListener {
                if (source == null) return@setOnClickListener
                openEpgEdits()
            }
            admin.cardAdminVpn.setOnClickListener { showVpnPane() }
            admin.cardAdminAbout.setOnClickListener { showAboutPane(fromAdmin = true) }
            admin.cardAdminFavorites.setOnClickListener { openFavoritesSetup() }
            admin.cardAdminParental.setOnClickListener {
                val saved = playlist ?: return@setOnClickListener
                showTool(ParentalFragment.newInstance(saved.id))
            }
            admin.cardAdminSetup.setOnClickListener { showAdminTools() }
            admin.cardAdminForce.setOnClickListener { startLocalDbPull() }
            admin.cardAdminRefreshAll.setOnClickListener { startFullCatalogRefresh() }
            admin.localDbCancel.setOnClickListener { cancelLocalDbPull() }
            admin.adminToolsBack.setOnClickListener { showAdminPane(admin.cardAdminSetup) }
            admin.btnMagicCleanup.setOnClickListener { runMagicCleanup() }
            admin.btnCopyConfigDevices.setOnClickListener { openCopyConfigToDevicesDialog() }
            paintProviderHealth()
            admin.adminQuietToggle.setOnClickListener { toggleAdminQuietHours() }
            admin.adminQuietSchedule.setOnClickListener { cycleAdminQuietSchedule() }
            admin.adminBackupLink.setOnClickListener { openBackupShortcut() }
            pendingVpnDetail?.let { admin.cardAdminVpnDetail.text = it }
        }
        panes.onDeviceInflated = { device ->
            device.deviceBack.setOnClickListener { showAdminPane(panes.cardAdminWeb) }
            device.deviceRemovePlaylist.setOnClickListener { confirmRemovePlaylist() }
            device.deviceAutoResume.setOnClickListener { toggleAutoResume() }
            paintAutoResume()
            pendingDeviceId?.let { device.deviceIdValue.text = it }
            dashboardUrlText?.let {
                device.deviceUrlValue.text = it
                device.deviceUrlValue.setTextColor(getColor(R.color.accent))
            }
        }
        panes.onVpnInflated = { vpn ->
            vpnUi = VpnUi(this, vpn) { vpnConsent.launch(it) }
            vpn.vpnBack.setOnClickListener { showAdminPane(panes.cardAdminVpn) }
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) vpnUi.start()
        }
        panes.onRefreshInflated = { refresh ->
            if (touchPrimary) {
                refresh.refreshNowCard.isFocusableInTouchMode = false
                refresh.refreshIntervalCard.isFocusableInTouchMode = false
            }
            refresh.refreshBack.setOnClickListener { showAdminPane(panes.cardAdminRefresh) }
            refresh.refreshNowCard.setOnClickListener { refreshPlaylist(quiet = true) }
            refresh.refreshIntervalCard.setOnClickListener { cycleRefreshInterval() }
            refresh.refreshIntervalValue.text = getString(R.string.refresh_every, intervalLabel(refreshMinutes))
            pendingRefreshStatus?.let { refresh.refreshStatus.text = it }
        }
    }

internal fun BrowseActivity.hostOnCreate(savedInstanceState: Bundle?) {
        val form = com.olympus.iptv.ui.DeviceForm
        val orientation = if (form.isTelevision(this)) {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else if (form.isTouchPrimary(this)) {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        } else {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        if (requestedOrientation != orientation) requestedOrientation = orientation
        try {
        programAdapter = ProgramGuideAdapter(
            context = this,
            onPlay = { channel, program -> playFromGuide(channel, program) },
            onScroll = { scrollProgramGuide(it) },
            onFocus = { channel, program ->
                showChannelDetail(channel)
                paintProgramSynopsis(channel, program)
            },
            onHold = { channel, _ -> showRowOptions(channel) }
        )
        binding = ActivityBrowseBinding.inflate(layoutInflater)
        panes = BrowseLazyPanes(binding)
        wireLazyPanes()
        setContentView(binding.root)
        watchBrowseWidth()
        binding.root.post {
            reportFullyDrawn()
            (application as OlympusIptvApp).warmAfterFirstFrame()
        }
        browseToolHost = BrowseToolHost(this, binding.toolOverlay)
        supportFragmentManager.setFragmentResultListener(EpgEditsFragment.RESULT_KEY, this) { _, _ ->
            applySavedLineup()
            if (!isDestroyed) showAdminPane(panes.cardAdminEpg)
        }
        supportFragmentManager.addOnBackStackChangedListener {
            if (supportFragmentManager.findFragmentById(R.id.toolHost) == null) {
                binding.toolOverlay.visibility = View.GONE
            }
        }
        touchPrimary = com.olympus.iptv.ui.DeviceForm.isTouchPrimary(this)
        if (touchPrimary) {
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
            com.olympus.iptv.ui.InsetsPad.apply(
                binding.guideShell,
                top = true,
                bottom = true,
                left = true,
                right = true
            )
            setupMobileChrome()
            enlargeTouchChips()
            categoryAdapter.phoneListMode = true
        }
        wireHomeContinue()
        setupGroupGenreChips()
        paintQueueChip()
        previewCtl = BrowsePreviewController(
            activity = this,
            binding = binding,
            touchPrimary = touchPrimary,
            epgNowTitle = { id ->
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
            },
            focusAllowsPreview = {
                binding.previewCard.visibility == View.VISIBLE ||
                    focusIsIn(binding.channelList) ||
                    focusIsIn(binding.programPane)
            },
            focusedChannelId = { focusedChannel?.id },
            allowPlayback = {
                !touchPrimary || binding.previewCard.visibility == View.VISIBLE
            }
        )
        window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener { _, newFocus ->
            val watching = newFocus != null &&
                (focusIsIn(binding.channelList) || focusIsIn(binding.programPane))
            val guidePreview = binding.previewCard.visibility == View.VISIBLE &&
                guideMenu == GuideMenu.PROGRAMS
            if (!watching && !guidePreview) previewCtl.pause()
        }
        epgCtl = BrowseEpgController(
            activity = this,
            binding = binding,
            programAdapter = programAdapter,
            halfHourMs = halfHourMs,
            epgCache = { epgCache }
        )

        val categorySpan = com.olympus.iptv.ui.DeviceForm.categoryColumns(this)
        binding.categoryList.layoutManager = androidx.recyclerview.widget.GridLayoutManager(this, categorySpan)
        binding.channelList.layoutManager = LinearLayoutManager(this)
        binding.categoryList.adapter = categoryAdapter
        binding.channelList.adapter = channelAdapter
        binding.programList.layoutManager = LinearLayoutManager(this)
        binding.programList.adapter = programAdapter
        val lowRam = com.olympus.iptv.ui.DeviceForm.isLowRam(this)
        binding.programList.setHasFixedSize(true)
        binding.programList.setItemViewCacheSize(if (lowRam) 6 else 12)
        binding.programList.recycledViewPool.setMaxRecycledViews(
            ProgramGuideAdapter.VIEW_PROGRAM,
            if (lowRam) 10 else if (touchPrimary) 12 else 24
        )
        (binding.programList.layoutManager as LinearLayoutManager).initialPrefetchItemCount =
            if (lowRam) 4 else 8
        binding.programList.itemAnimator = null
        binding.categoryList.itemAnimator = null
        binding.channelList.itemAnimator = null
        binding.categoryList.setHasFixedSize(true)
        binding.channelList.setHasFixedSize(true)
        binding.categoryList.setItemViewCacheSize(if (lowRam) 6 else if (touchPrimary) 8 else 12)
        binding.channelList.setItemViewCacheSize(if (lowRam) 8 else if (touchPrimary) 12 else 20)
        (binding.categoryList.layoutManager as androidx.recyclerview.widget.GridLayoutManager)
            .initialPrefetchItemCount = categorySpan * 2
        (binding.channelList.layoutManager as LinearLayoutManager).initialPrefetchItemCount =
            if (touchPrimary) 4 else 8
        binding.channelList.recycledViewPool.setMaxRecycledViews(0, if (touchPrimary) 16 else 32)
        binding.channelList.recycledViewPool.setMaxRecycledViews(1, if (touchPrimary) 8 else 16)

        setupPipSwipeOpen()
        lifecycleScope.launch {
            pipGestures = withContext(Dispatchers.IO) {
                (application as OlympusIptvApp).playlistStore.pipSwipeHome()
            }
        }
        val guideRepaintObserver = object : androidx.recyclerview.widget.RecyclerView.AdapterDataObserver() {
            override fun onChanged() = scheduleGuideRealign()
            override fun onItemRangeChanged(positionStart: Int, itemCount: Int) = scheduleGuideRealign()
            override fun onItemRangeChanged(positionStart: Int, itemCount: Int, payload: Any?) {
                if (payload == null) scheduleGuideRealign()
            }
            override fun onItemRangeInserted(positionStart: Int, itemCount: Int) = scheduleGuideRealign()
            override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) = scheduleGuideRealign()
            override fun onItemRangeMoved(fromPosition: Int, toPosition: Int, itemCount: Int) = scheduleGuideRealign()
        }
        channelAdapter.registerAdapterDataObserver(guideRepaintObserver)
        programAdapter.registerAdapterDataObserver(guideRepaintObserver)
        binding.channelList.addOnScrollListener(object : androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: androidx.recyclerview.widget.RecyclerView, newState: Int) {
                if (newState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_DRAGGING) {
                    binding.programList.stopScroll()
                    guideScrollDriver = recyclerView
                }
                val idle = newState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE
                channelAdapter.setScrolling(!idle)
                if (idle) {
                    if (guideScrollDriver == null || guideScrollDriver == recyclerView) {
                        alignGuide(recyclerView, binding.programList)
                    }
                    if (binding.programList.scrollState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE) {
                        guideScrollDriver = null
                    }
                    val layout = recyclerView.layoutManager as? LinearLayoutManager ?: return
                    val last = layout.findLastVisibleItemPosition()
                    channelAdapter.refreshLogos(layout.findFirstVisibleItemPosition(), last)
                    val prefetchCount = if (touchPrimary) 24 else 36
                    channelAdapter.prefetch(recyclerView.context, last + 1, prefetchCount, 24)
                    if (!touchPrimary) scheduleEpisodePrefetch()
                    loadVisibleGuidePrograms()
                    prefetchEpg(visibleChannels)
                    preloadGuideAhead()
                }
            }

            override fun onScrolled(recyclerView: androidx.recyclerview.widget.RecyclerView, dx: Int, dy: Int) {
                if (dy != 0 && !guideScrollSync && (guideScrollDriver == null || guideScrollDriver == recyclerView)) {
                    guideScrollDriver = recyclerView
                    syncGuideScrollStep(recyclerView, binding.programList, dy)
                }
                if (dy <= 0 || selectedCategoryId == null || selectedCategoryId == PlaylistLoader.FAVORITES_ID) return
                maybePrefetchGroupPage(recyclerView)
            }
        })
        binding.programList.addOnScrollListener(object : androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: androidx.recyclerview.widget.RecyclerView, newState: Int) {
                if (newState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_DRAGGING) {
                    binding.channelList.stopScroll()
                    guideScrollDriver = recyclerView
                }
                if (newState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE) {
                    if (guideScrollDriver == null || guideScrollDriver == recyclerView) {
                        alignGuide(recyclerView, binding.channelList)
                    }
                    if (binding.channelList.scrollState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE) {
                        guideScrollDriver = null
                    }
                    loadVisibleGuidePrograms()
                    preloadGuideAhead()
                }
            }

            override fun onScrolled(recyclerView: androidx.recyclerview.widget.RecyclerView, dx: Int, dy: Int) {
                if (dy != 0 && !guideScrollSync && (guideScrollDriver == null || guideScrollDriver == recyclerView)) {
                    guideScrollDriver = recyclerView
                    syncGuideScrollStep(recyclerView, binding.channelList, dy)
                }
                if (dy > 0) maybePrefetchGroupPage(recyclerView)
            }
        })
        focusHandler.postDelayed(object : Runnable {
            override fun run() {
                val playbackHold = (application as OlympusIptvApp).playbackHoldsDevice()
                if (!playbackHold && !isDestroyed && section == GuideSection.TV &&
                    (binding.groupColumn.visibility == View.VISIBLE || binding.programPane.visibility == View.VISIBLE)
                ) {
                    refreshGroupCounts()
                }
                if (!playbackHold && binding.programPane.visibility == View.VISIBLE) {
                    val now = com.olympus.iptv.playlist.EpgUtils.now()
                    val start = GuideMetrics.start(now, halfHourMs)
                    if (programAdapter.setWindow(start, GuideMetrics.end(start))) {
                        buildProgramHeader()
                    }
                    lifecycleScope.launch(Dispatchers.IO) { epgRepo.evictExpired(now) }
                    positionNowLine(programAdapter.scrollX)
                    if (binding.guideDate.visibility == View.VISIBLE) tickGuideHeader()

                    val layout = binding.programList.layoutManager as? LinearLayoutManager
                    if (layout != null && visibleChannels.isNotEmpty()) {
                        val first = layout.findFirstVisibleItemPosition().coerceAtLeast(0)
                        val last = layout.findLastVisibleItemPosition().coerceAtMost(visibleChannels.lastIndex)
                        if (last >= first) {
                            val staleChannels = ArrayList<Channel>()
                            for (idx in first..last) {
                                val ch = visibleChannels[idx]
                                val list = programAdapter.programsFor(ch.id)
                                if (list == null || list.none { it.endMillis > now }) {
                                    epgCache.remove(ch.id)
                                    staleChannels.add(ch)
                                } else {
                                    val cachedNow = epgCache[ch.id]?.now
                                    if (cachedNow != null && cachedNow.endMillis <= now) {
                                        rememberEpg(ch.id, com.olympus.iptv.playlist.EpgUtils.nowNext(list, now))
                                        channelAdapter.notifyEpgChanged(ch.id)
                                    }
                                }
                            }
                            if (staleChannels.isNotEmpty()) {
                                val saved = playlist
                                if (saved != null) {
                                    lifecycleScope.launch {
                                        for (ch in staleChannels) {
                                            val updated = runCatching { epgRepo.upcoming(saved, ch) }.getOrNull()
                                            if (!updated.isNullOrEmpty() && !isDestroyed) {
                                                programAdapter.put(ch.id, updated)
                                            }
                                        }
                                        if (!isDestroyed) {
                                            programAdapter.redrawChannels(staleChannels.map { it.id })
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (section == GuideSection.TV && selectedCategoryId != null && selectedCategoryId != PlaylistLoader.FAVORITES_ID) {
                        val snapshot = visibleChannels.toList()
                        val beforeCount = snapshot.size
                        val categoryId = selectedCategoryId
                        lifecycleScope.launch {
                            val refreshed = withContext(Dispatchers.Default) {
                                prepareGroup(snapshot, activeConfig)
                            }
                            if (isDestroyed || selectedCategoryId != categoryId) return@launch
                            if (refreshed.size != beforeCount) showChannels()
                        }
                    }
                }
                focusHandler.postDelayed(this, 30_000)
            }
        }, 30_000)

        binding.tabLive.setOnClickListener { openSection(GuideSection.TV, moveFocus = true) }
        binding.tabVod.setOnClickListener { openSection(GuideSection.MOVIES, moveFocus = true) }
        binding.tabShows.setOnClickListener { openSection(GuideSection.SHOWS, moveFocus = true) }
        binding.navFresh.setOnClickListener { openFreshBrowse() }
        binding.tabSports.setOnClickListener {
            if (holdForLocalDb()) return@setOnClickListener
            startActivity(com.olympus.iptv.sources.HubActivity.intent(this, com.olympus.iptv.sources.HubActivity.MODE_SPORTS, playlist?.id))
        }
        binding.tabMusic.setOnClickListener {
            if (holdForLocalDb()) return@setOnClickListener
            startActivity(com.olympus.iptv.sources.HubActivity.intent(this, com.olympus.iptv.sources.HubActivity.MODE_MUSIC, playlist?.id))
        }
        binding.btnSources.setOnClickListener {
            if (holdForLocalDb()) return@setOnClickListener
            startActivity(com.olympus.iptv.sources.HubActivity.intent(this, com.olympus.iptv.sources.HubActivity.MODE_SOURCES, playlist?.id))
        }
        binding.navQueue.setOnClickListener { binding.btnQueue.performClick() }
        binding.navRemind.setOnClickListener { binding.btnRemind.performClick() }
        if (touchPrimary) {
            listOf(
                binding.btnSearch, binding.tabLive, binding.tabVod, binding.tabShows,
                binding.tabSports, binding.tabMusic, binding.btnSources,
                binding.btnLibrary, binding.btnRecord, binding.btnAdmin, binding.btnAbout
            ).forEach { item ->
                item.isFocusableInTouchMode = false
            }
        }
        binding.btnQueue.setOnClickListener {
            if (holdForLocalDb()) return@setOnClickListener
            val saved = playlist ?: return@setOnClickListener
            startActivity(LibraryActivity.intent(this, saved.id, tab = 0))
        }
        binding.btnFresh.setOnClickListener {
            if (holdForLocalDb()) return@setOnClickListener
            openFreshBrowse()
        }
        binding.btnLibrary.setOnClickListener {
            if (holdForLocalDb()) return@setOnClickListener
            val saved = playlist ?: return@setOnClickListener
            startActivity(LibraryActivity.intent(this, saved.id))
        }
        binding.btnSearch.setOnClickListener {
            if (holdForLocalDb()) return@setOnClickListener
            openSearch()
        }
        binding.channelFinder.setOnClickListener { openSearch() }
        binding.contentHint.setOnClickListener { openVodTools() }
        binding.contentHint.isClickable = true
        binding.contentHint.isFocusable = true
        binding.btnRecord.setOnClickListener {
            if (holdForLocalDb()) return@setOnClickListener
            val saved = playlist ?: return@setOnClickListener
            startActivity(RecordActivity.intent(this, saved.id))
        }
        binding.btnRemind.setOnClickListener {
            if (holdForLocalDb()) return@setOnClickListener
            val saved = playlist ?: return@setOnClickListener
            startActivity(LibraryActivity.intent(this, saved.id, tab = 2))
        }
        binding.guideNow.setOnClickListener { jumpGuideToNow() }
        binding.btnParental.setOnClickListener {
            if (holdForLocalDb()) return@setOnClickListener
            val saved = playlist ?: return@setOnClickListener
            showTool(ParentalFragment.newInstance(saved.id))
        }
        binding.btnAdmin.setOnClickListener {
            if (holdForLocalDb()) return@setOnClickListener
            if (panes.isAdminVisible()) showBlank() else showAdminPane()
        }
        binding.btnLastGroup.setOnClickListener { openLastGroup() }
        binding.btnAbout.setOnClickListener {
            if (holdForLocalDb()) return@setOnClickListener
            if (panes.isAboutVisible()) showBlank() else showAboutPane()
        }
        binding.btnFavoritesSetup.setOnClickListener { openFavoritesSetup() }
        binding.tabLive.isSelected = true
        binding.navRail.post { tightenNavRail() }
        showLoading(true)

        lifecycleScope.launch {
            val account = resolveAccount() ?: return@launch
            bootstrap(account)
        }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            com.olympus.iptv.AppLog.error("Guide", "The guide failed to open", error)
            val message = android.widget.TextView(this)
            message.setTextColor(getColor(R.color.text_primary))
            message.text = getString(R.string.favorites_setup_guide_failed)
            message.setPadding(48, 48, 48, 48)
            setContentView(message)
        }
    }

internal suspend fun BrowseActivity.resolveAccount(): SavedPlaylist? {
        val app = application as OlympusIptvApp
        val (saved, favoritesReady) = withContext(Dispatchers.IO) { app.playlistStore.opening() }
        if (saved == null || saved.email.isNullOrBlank()) {
            startActivity(Intent(this, com.olympus.iptv.ui.login.LoginActivity::class.java))
            finishNoAnim()
            return null
        }
        val ready = withContext(Dispatchers.IO) {
            if (favoritesReady == true) return@withContext true
            val already = app.catalogDb.hasLibrary(saved.id)
            if (already) app.playlistStore.setFavoritesSetupDone(true)
            already
        }
        if (!ready) {
            startActivity(
                Intent(this, com.olympus.iptv.ui.login.FavoritesSetupActivity::class.java)
                    .putExtra(com.olympus.iptv.ui.login.FavoritesSetupActivity.EXTRA_PLAYLIST_ID, saved.id)
            )
            finishNoAnim()
            return null
        }
        return saved
    }

internal fun BrowseActivity.showSavedGroups(
        categories: List<com.olympus.iptv.data.Category>,
        counts: Map<String, Int>
    ) {
        if (categories.isEmpty() || isDestroyed) return
        if ((application as OlympusIptvApp).credentialsInvalid(playlist?.id)) {
            showProviderLoginRejected()
            return
        }
        val fetched = LoadedPlaylist(liveCategories = categories, liveChannels = emptyList())
        source = fetched
        loaded = fetched
        if (counts.isNotEmpty()) groupCounts = counts
        selectedCategoryId = PlaylistLoader.FAVORITES_ID
        section = GuideSection.TV
        kind = ContentKind.LIVE
        showGuide()
        showLoading(false)
        if (!welcomeHome()) {
            binding.tabLive.isSelected = true
            binding.tabVod.isSelected = false
            binding.tabShows.isSelected = false
            binding.navFresh.isSelected = false
            armGroupFocus()
        }
        if (binding.groupColumn.visibility == View.VISIBLE) {
            render(restoreFocus = landOnGroups)
        } else {
            render(restoreFocus = false, reloadChannels = false)
        }
    }

internal fun BrowseActivity.rememberGuideGroups(
        playlistId: String,
        categories: List<com.olympus.iptv.data.Category>
    ) {
        if (playlistId.isBlank() || categories.isEmpty()) return
        val app = application as OlympusIptvApp
        app.appScope.launch(Dispatchers.IO) {
            val text = buildString {
                append(playlistId)
                append('\n')
                for (category in categories.take(400)) {
                    append(category.id.replace('\t', ' ').replace('\n', ' '))
                    append('\t')
                    append(category.name.replace('\t', ' ').replace('\n', ' '))
                    append('\n')
                }
            }
            runCatching { java.io.File(app.filesDir, "guide-groups.txt").writeText(text) }.let { }
        }
    }

internal fun BrowseActivity.rememberGuideCounts(playlistId: String, counts: Map<String, Int>) {
        if (playlistId.isBlank() || counts.isEmpty()) return
        val app = application as OlympusIptvApp
        app.appScope.launch(Dispatchers.IO) {
            val text = buildString {
                append(playlistId)
                append('\n')
                var written = 0
                for ((id, count) in counts) {
                    if (written++ == 400) break
                    append(id.replace('\t', ' ').replace('\n', ' '))
                    append('\t')
                    append(count)
                    append('\n')
                }
            }
            runCatching { java.io.File(app.filesDir, "guide-counts.txt").writeText(text) }.let { }
        }
    }

internal fun BrowseActivity.readGuideOpen(
        playlistId: String
    ): Pair<List<com.olympus.iptv.data.Category>, Map<String, Int>>? {
        val dir = (application as OlympusIptvApp).filesDir
        val groups = java.io.File(dir, "guide-groups.txt")
        if (!groups.exists()) return null
        val lines = runCatching { groups.readLines() }.getOrNull() ?: return null
        if (lines.firstOrNull() != playlistId) return null
        val categories = ArrayList<com.olympus.iptv.data.Category>()
        for (line in lines.drop(1)) {
            val tab = line.indexOf('\t')
            if (tab <= 0) continue
            categories.add(
                com.olympus.iptv.data.Category(
                    id = line.substring(0, tab),
                    name = line.substring(tab + 1)
                )
            )
        }
        if (categories.isEmpty()) return null
        val counts = HashMap<String, Int>()
        val countFile = java.io.File(dir, "guide-counts.txt")
        val countLines = runCatching { countFile.readLines() }.getOrNull().orEmpty()
        if (countLines.firstOrNull() == playlistId) {
            for (line in countLines.drop(1)) {
                val tab = line.indexOf('\t')
                if (tab <= 0) continue
                val count = line.substring(tab + 1).toIntOrNull() ?: continue
                counts[line.substring(0, tab)] = count
            }
        }
        return categories to counts
    }

internal suspend fun BrowseActivity.bootstrap(savedIn: SavedPlaylist) {
        val app = application as OlympusIptvApp
        val store = app.playlistStore
        var saved = savedIn
        try {
        if (!saved.includeVod) {
            saved = saved.copy(includeVod = true)
            val fixed = saved
            lifecycleScope.launch(Dispatchers.IO) { store.saveSession(fixed) }
        }
        playlist = saved
        app.warmFresh(saved.id)
        com.olympus.iptv.playlist.DispatcharrLive.ensure(saved)
        showLoading(true)
        tuneFromLauncher(saved.id)
        groupCountriesReady = false
        groupCountriesQueued = false
        groupCountriesLoaded = false
        groupCountries = emptyMap()
        binding.tabVod.visibility = View.VISIBLE
        binding.tabShows.visibility = View.VISIBLE
        section = GuideSection.TV
        kind = ContentKind.LIVE
        selectedCategoryId = PlaylistLoader.FAVORITES_ID
        if (railBrowse()) guideMenu = GuideMenu.CHANNELS
        val db = app.catalogDb
        coroutineScope {
            val favoritesJob = async(Dispatchers.IO) { store.favorites(saved.id) }
            val deviceJob = async(Dispatchers.IO) { store.deviceId() }
            val lineupJob = async(Dispatchers.IO) { store.lineup(saved.id) }
            val hideEmptyJob = async(Dispatchers.IO) {
                store.hideEmptyGroups().also { hideEmptyGroups = it }
            }
            val densityJob = async(Dispatchers.IO) {
                store.guideDensity().also { guideDensity = it }
            }
            launch {
                val deviceId = deviceJob.await()
                if (isDestroyed) return@launch
                pendingDeviceId = deviceId
                panes.deviceOrNull?.deviceIdValue?.text = deviceId
            }
            val localLineup = lineupJob.await()
            applyFavorites(favoritesJob.await())
            activeConfig = localLineup
            showLoading(true)
            val loginJob = async(Dispatchers.IO) {
                com.olympus.iptv.playlist.ProviderAuth.check(saved)
            }
            var liveCategories = withContext(Dispatchers.IO) {
                db.readCategoriesOnly(saved.id, CatalogDb.LIVE)
            }
            val login = loginJob.await()
            app.noteProviderLogin(saved.id, login)
            if (login == com.olympus.iptv.playlist.ProviderLoginState.INVALID) {
                showProviderLoginRejected()
                return@coroutineScope
            }
            if (liveCategories.isNotEmpty()) {
                loadingFromDb = true
                showCatalog(
                    LoadedPlaylist(liveCategories = liveCategories, liveChannels = emptyList()),
                    localLineup,
                    openGuide = true
                )
                showGuide()
                showLoading(false)
                rememberGuideGroups(saved.id, liveCategories)
            } else {
                com.olympus.iptv.playlist.CatalogIngest.start(app, saved)
            }
            val catalogJob = app.catalogRefresh
            val rememberedOpen = withContext(Dispatchers.IO) { readGuideOpen(saved.id) }
            if (groupCounts.isEmpty() && rememberedOpen?.second?.isNotEmpty() == true) {
                groupCounts = rememberedOpen.second
            }
            if (liveCategories.isEmpty()) {
                withTimeoutOrNull(120_000L) { app.catalogLiveReady?.await() }
                liveCategories = withContext(Dispatchers.IO) {
                    db.readCategoriesOnly(saved.id, CatalogDb.LIVE)
                }
            }
            if (liveCategories.isEmpty() && catalogJob?.isActive == true) {
                withTimeoutOrNull(120_000L) { catalogJob.join() }
                liveCategories = withContext(Dispatchers.IO) {
                    db.readCategoriesOnly(saved.id, CatalogDb.LIVE)
                }
            }
            if (liveCategories.isEmpty()) {
                val remembered = withContext(Dispatchers.IO) { readGuideOpen(saved.id) }?.first.orEmpty()
                if (remembered.isNotEmpty()) liveCategories = remembered
            }
            moviesPending = true
            showsPending = true
            if (liveCategories.isEmpty()) {
                showLoading(true)
                com.olympus.iptv.playlist.CatalogIngest.start(app, saved)
                withTimeoutOrNull(120_000L) { app.catalogRefresh?.join() }
                liveCategories = withContext(Dispatchers.IO) {
                    db.readCategoriesOnly(saved.id, CatalogDb.LIVE)
                }
            }
            if (liveCategories.isNotEmpty()) {
                loadingFromDb = true
                showCatalog(
                    LoadedPlaylist(liveCategories = liveCategories, liveChannels = emptyList()),
                    localLineup,
                    openGuide = true
                )
                showGuide()
                if (!welcomeHome()) {
                    binding.tabLive.isSelected = true
                    binding.tabVod.isSelected = false
                    binding.tabShows.isSelected = false
                    binding.navFresh.isSelected = false
                    armGroupFocus()
                    focusGroups()
                }
                showLoading(false)
                rememberGuideGroups(saved.id, liveCategories)
            } else {
                showLoading(true)
            }
            val pull = app.catalogRefresh
            if (pull?.isActive == true || liveCategories.isEmpty()) {
                launch {
                    var shown = liveCategories.isNotEmpty()
                    for (attempt in 0 until 12) {
                        if (isDestroyed) return@launch
                        val running = app.catalogRefresh
                        if (running?.isActive == true) {
                            withTimeoutOrNull(15_000L) { running.join() }
                        }
                        if (!shown) {
                            val cats = withContext(Dispatchers.IO) {
                                db.readCategoriesOnly(saved.id, CatalogDb.LIVE)
                            }
                            if (app.credentialsInvalid(saved.id)) {
                                showProviderLoginRejected()
                                return@launch
                            }
                            if (cats.isNotEmpty() && !isDestroyed) {
                                showCatalog(
                                    LoadedPlaylist(liveCategories = cats, liveChannels = emptyList()),
                                    localLineup,
                                    openGuide = true
                                )
                                showGuide()
                                if (!welcomeHome()) {
                                    armGroupFocus()
                                    focusGroups()
                                }
                                showLoading(false)
                                rememberGuideGroups(saved.id, cats)
                                shown = true
                            } else if (app.catalogRefresh?.isActive != true) {
                                com.olympus.iptv.playlist.CatalogIngest.start(app, saved)
                            }
                        }
                        if (shown && (section == GuideSection.MOVIES || section == GuideSection.SHOWS)) {
                            ensureSavedBuckets(true)
                        }
                        if (shown && app.catalogRefresh?.isActive != true) break
                        if (!shown) delay(2_000L)
                    }
                    if (!isDestroyed) ensureSavedBuckets(true)
                }
            }
        }
        if (app.credentialsInvalid(saved.id)) {
            showProviderLoginRejected()
        } else {
            maybeAutoResume(saved.id)
            ensureLibrary(GuideSection.MOVIES)
            ensureLibrary(GuideSection.SHOWS)
        }
        ensureRefreshLoop()
        showDashboardAddress()
        syncSharedLineup()
        runCatching { RecordingService.start(this) }
            .onFailure { com.olympus.iptv.AppLog.error("Guide", "Recording service did not start", it) }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            com.olympus.iptv.AppLog.error("Guide", "The guide failed to open", error)
            if (!isDestroyed) {
                android.widget.Toast.makeText(this, R.string.favorites_setup_guide_failed, android.widget.Toast.LENGTH_LONG).show()
                showLoading(false)
            }
        } finally {
            val ready = loaded?.liveCategories?.isNotEmpty() == true
            if (!isDestroyed && ready) showLoading(false)
        }
    }

internal fun BrowseActivity.syncSharedLineup() {
        val saved = playlist ?: return
        val email = saved.email?.trim().orEmpty()
        if (email.isBlank()) return
        val app = application as OlympusIptvApp
        app.appScope.launch {
            delay(8_000L)
            while (app.playbackHoldsDevice()) delay(5_000L)
            val client = LineupClient(screen())
            val deviceId: String
            val local: LineupConfig
            coroutineScope {
                val deviceJob = async { app.playlistStore.deviceId() }
                val lineupJob = async { app.playlistStore.lineup(saved.id) }
                deviceId = deviceJob.await()
                local = lineupJob.await()
            }
            val merged = runCatching { client.reconcile(email, deviceId, local) }.getOrNull()
            if (merged == null) {
                publishSharedCatalog(app, client, saved.id, email, deviceId)
                return@launch
            }
            if (merged.revision != local.revision) app.playlistStore.saveLineup(saved.id, merged)
            val prefixes = merged.namePrefixes.orEmpty()
            val suffixes = merged.nameSuffixes.orEmpty()
            val synced = coroutineScope {
                val namesJob = async {
                    if ((prefixes.isNotEmpty() || suffixes.isNotEmpty()) &&
                        (prefixes != local.namePrefixes.orEmpty() || suffixes != local.nameSuffixes.orEmpty())
                    ) {
                        runCatching { app.catalogDb.rewriteNames(saved.id, prefixes, suffixes) }.let { }
                    }
                }
                val favoritesJob = async {
                    val localFavorites = app.playlistStore.favorites(saved.id)
                    val localRevision = app.playlistStore.favoritesRevision(saved.id)
                    localFavorites to localRevision to runCatching {
                        client.syncFavorites(email, deviceId, localFavorites, localRevision)
                    }.getOrNull()
                }
                namesJob.await()
                val (currentFavorites, remoteFavorites) = favoritesJob.await()
                val (localFavorites, localRevision) = currentFavorites
                if (remoteFavorites != null && remoteFavorites != (localFavorites to localRevision)) {
                    remoteFavorites
                } else {
                    null
                }
            }
            if (synced != null) {
                app.playlistStore.saveFavorites(saved.id, synced.first, synced.second)
                withContext(Dispatchers.Main) {
                    if (!isDestroyed) {
                        applyFavorites(synced.first)
                        if (selectedCategoryId == PlaylistLoader.FAVORITES_ID &&
                            binding.groupColumn.visibility == View.VISIBLE
                        ) {
                            showChannels()
                        }
                    }
                }
            }
            if (!sameLineupEdits(merged, local) && app.stagedLineup?.first != saved.id) {
                withContext(Dispatchers.Main) {
                    if (!isDestroyed) {
                        activeConfig = merged
                        epgRepo.useNameEpg(merged.nameEpg == true)
                        renderedSection = null
                        if (binding.groupColumn.visibility == View.VISIBLE && loaded != null) {
                            render(restoreFocus = false)
                        }
                    }
                }
            }
            publishSharedCatalog(app, client, saved.id, email, deviceId)
        }
    }

internal suspend fun BrowseActivity.publishSharedCatalog(
        app: OlympusIptvApp,
        client: LineupClient,
        playlistId: String,
        email: String,
        deviceId: String
    ) {
        val stamp = app.catalogDb.libraryStamp(playlistId).toString()
        val savedStamp = app.playlistStore.catalogStamp(playlistId)
        val savedCountries = app.playlistStore.countryStamp(playlistId)
        if (stamp != savedStamp) {
            app.playlistStore.saveCatalogStamp(playlistId, stamp)
        }
        app.catalogDb.releaseSearchExport()
        val snapshot = withContext(Dispatchers.IO) { app.catalogDb.dashboardSnapshot(playlistId) }
        val countries = snapshot.countries
        val countryStamp = countries.joinToString("|") { "${it.id}:${it.count}" }
        if (countryStamp != savedCountries || stamp != savedStamp) {
            runCatching { client.publishSnapshot(email, deviceId, snapshot, stamp.toLongOrNull() ?: 0L) }.let { }
            app.playlistStore.saveCountryStamp(playlistId, countryStamp)
        }
        val remoteWatch = runCatching { client.fetchWatchHistory(email, deviceId) }.getOrDefault(emptyList())
        for (entry in remoteWatch) {
            val cid = entry.channelId?.takeIf { it.isNotBlank() } ?: continue
            val localMatch = recentEntries.firstOrNull { it.channelId == cid }
            if (localMatch == null || (entry.updatedAt ?: 0L) > (localMatch.updatedAt ?: 0L)) {
                runCatching { app.playlistStore.rememberWatch(playlistId, entry) }.let { }
            }
        }
        runCatching {
            val localBook = app.playlistStore.recordingBook(playlistId)
            val remoteBook = client.syncRecordings(email, deviceId, localBook)
            if ((remoteBook.revision ?: 0L) > (localBook.revision ?: 0L)) {
                app.playlistStore.saveRecordingBook(playlistId, remoteBook)
                RecordingService.start(app)
            }
        }.let { }
    }

internal fun BrowseActivity.sameLineupEdits(left: LineupConfig, right: LineupConfig): Boolean {
        return left.hiddenCountries.orEmpty() == right.hiddenCountries.orEmpty() &&
            left.hiddenGroups.orEmpty() == right.hiddenGroups.orEmpty() &&
            left.hiddenChannels.orEmpty() == right.hiddenChannels.orEmpty() &&
            left.groupNames.orEmpty() == right.groupNames.orEmpty() &&
            left.channelNames.orEmpty() == right.channelNames.orEmpty() &&
            left.groupOrder.orEmpty() == right.groupOrder.orEmpty() &&
            left.channelOrder.orEmpty() == right.channelOrder.orEmpty() &&
            left.namePrefixes.orEmpty() == right.namePrefixes.orEmpty() &&
            left.nameSuffixes.orEmpty() == right.nameSuffixes.orEmpty() &&
            (left.nameEpg == true) == (right.nameEpg == true) &&
            left.groupFind.orEmpty() == right.groupFind.orEmpty() &&
            left.groupReplace.orEmpty() == right.groupReplace.orEmpty() &&
            left.groupPins.orEmpty() == right.groupPins.orEmpty() &&
            (left.includeInternational == true) == (right.includeInternational == true)
    }

internal fun BrowseActivity.intervalLabel(minutes: Int): String = when (minutes) {
        15 -> getString(R.string.refresh_15)
        30 -> getString(R.string.refresh_30)
        60 -> getString(R.string.refresh_60)
        120 -> getString(R.string.refresh_120)
        360 -> getString(R.string.refresh_360)
        720 -> getString(R.string.refresh_720)
        1440 -> getString(R.string.refresh_1440)
        else -> getString(R.string.refresh_60)
    }

internal fun BrowseActivity.absorbNewCategories(
        live: List<Category>,
        vod: List<Category>,
        series: List<Category>,
        liveChannels: List<Channel> = emptyList(),
        vodChannels: List<Channel> = emptyList(),
        seriesChannels: List<Channel> = emptyList()
    ) {
        val base = source
        var changed = false
        if (base != null && (live.isNotEmpty() || vod.isNotEmpty() || series.isNotEmpty())) {
            val next = base.copy(
                liveCategories = mergeCategories(base.liveCategories, live),
                vodCategories = mergeCategories(base.vodCategories, vod),
                seriesCategories = mergeCategories(base.seriesCategories.orEmpty(), series)
            )
            changed = next.liveCategories.size != base.liveCategories.size ||
                next.vodCategories.size != base.vodCategories.size ||
                next.seriesCategories.orEmpty().size != base.seriesCategories.orEmpty().size
            if (changed) {
                source = next
                loaded = next
                (application as OlympusIptvApp).guideSource = next
            }
        }
        val hold = binding.groupColumn.visibility != View.VISIBLE
        if (hold) {
            if (changed || liveChannels.isNotEmpty() || vodChannels.isNotEmpty() || seriesChannels.isNotEmpty()) {
                groupsNeedRefresh = changed
                pendingLive.addAll(liveChannels)
                pendingVod.addAll(vodChannels)
                pendingSeries.addAll(seriesChannels)
            }
            return
        }
        if (changed) render(restoreFocus = false, reloadChannels = false)
        queueNewChannels(liveChannels, vodChannels, seriesChannels)
    }

internal fun BrowseActivity.publishAdded(delta: CatalogDb.Added, bucket: String) {
        if (delta.channels.isEmpty() && delta.categories.isEmpty()) return
        if (isDestroyed) return
        lifecycleScope.launch {
            libraryMutex.withLock {
                if (isDestroyed) return@withLock
                val base = source ?: LoadedPlaylist(emptyList(), emptyList())
                val next = when (bucket) {
                    CatalogDb.LIVE -> base.copy(
                        liveCategories = mergeCategories(base.liveCategories, delta.categories),
                        liveChannels = emptyList()
                    )
                    CatalogDb.VOD -> base.copy(
                        vodCategories = mergeCategories(base.vodCategories, delta.categories),
                        vodChannels = emptyList(),
                        vodLoadFailed = false,
                        vodLoadError = null
                    )
                    else -> base.copy(
                        seriesCategories = mergeCategories(base.seriesCategories.orEmpty(), delta.categories),
                        seriesChannels = emptyList(),
                        seriesLoadFailed = false,
                        seriesLoadError = null
                    )
                }
                val playlistId = playlist?.id ?: return@withLock
                val config = withContext(Dispatchers.IO) {
                    (application as OlympusIptvApp).playlistStore.lineup(playlistId)
                }
                val openGuide = loaded == null &&
                    !panes.isDeviceVisible() &&
                    !panes.isAboutVisible() &&
                    !panes.isAdminVisible() &&
                    binding.blankPane.visibility != View.VISIBLE &&
                    !panes.isRefreshVisible() &&
                    !panes.isVpnVisible()
                if (bucket == CatalogDb.VOD) moviesPending = false
                if (bucket == CatalogDb.SERIES) showsPending = false
                showCatalog(next, config, openGuide = openGuide && next.liveChannels.isNotEmpty())
                showLoading(false)
            }
        }
    }

internal fun BrowseActivity.mergeCategories(current: List<com.olympus.iptv.data.Category>, extra: List<com.olympus.iptv.data.Category>): List<com.olympus.iptv.data.Category> {
        if (extra.isEmpty()) return current
        val known = current.map { it.id }.toSet()
        return current + extra.filter { it.id !in known }
    }

internal fun BrowseActivity.publishGuide() {
        val app = application as OlympusIptvApp
        app.guidePlaylistId = playlist?.id
        binding.btnSearch.isEnabled = true
        binding.btnAdmin.isEnabled = true
    }

internal fun BrowseActivity.offerRecording(channel: Channel) {
        if (channel.kind != ContentKind.LIVE || !channel.seriesId.isNullOrBlank()) return
        val saved = playlist ?: return
        val known = epgCache[channel.id]
        if (known != null) {
            RecordPrompt.show(this, saved.id, channel, known.now, known.next)
            return
        }
        lifecycleScope.launch {
            val epg = withContext(Dispatchers.IO) {
                (application as OlympusIptvApp).epgRepository.nowNext(saved, channel)
            }
            if (isDestroyed) return@launch
            rememberEpg(channel.id, epg)
            RecordPrompt.show(screen(), saved.id, channel, epg.now, epg.next)
        }
    }

internal fun BrowseActivity.openSearch() {
        if (source == null) return
        startActivity(Intent(this, SearchActivity::class.java))
    }

internal fun BrowseActivity.generationFor(sectionNow: GuideSection): Int = when (sectionNow) {
        GuideSection.TV -> liveIndexGeneration
        GuideSection.MOVIES -> vodIndexGeneration
        GuideSection.SHOWS -> seriesIndexGeneration
    }

internal fun BrowseActivity.applySavedLineup() {
        val saved = playlist ?: return
        val app = application as OlympusIptvApp
        epgCache.clear()
        epgRecent.clear()
        val staged = app.stagedLineup?.takeIf { it.first == saved.id }?.second
        channelJob?.cancel()
        channelQuery++
        binding.lineupStatus.visibility = View.GONE
        if (staged != null) {
            activeConfig = staged
            epgRepo.useNameEpg(staged.nameEpg == true)
            renderedSection = null
            lifecycleScope.launch(Dispatchers.IO) {
                val stored = app.playlistStore.lineup(saved.id)
                if ((stored.revision ?: 0L) <= (staged.revision ?: 0L)) return@launch
                app.stagedLineup = saved.id to stored
                withContext(Dispatchers.Main) {
                    if (isDestroyed) return@withContext
                    activeConfig = stored
                    epgRepo.useNameEpg(stored.nameEpg == true)
                    renderedSection = null
                    if (loaded != null) render(restoreFocus = false)
                }
            }
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val config = app.playlistStore.lineup(saved.id)
            withContext(Dispatchers.Main) {
                if (isDestroyed) return@withContext
                activeConfig = config
                epgRepo.useNameEpg(config.nameEpg == true)
                renderedSection = null
            }
        }
    }

internal fun BrowseActivity.openEpgEdits() {
        val saved = playlist ?: return
        settingsReturnCard = panes.cardAdminEpg
        showTool(EpgEditsFragment.newInstance(saved.id, kind, saved.includeVod))
    }

internal fun BrowseActivity.rememberReturnScreen() {
        if (binding.groupColumn.visibility == View.VISIBLE) returnToGuide = true
        else if (binding.blankPane.visibility == View.VISIBLE) returnToGuide = false
    }

internal fun BrowseActivity.backFromOverlay() {
        val rail = when {
            panes.isAboutVisible() -> binding.btnAbout
            panes.isAdminVisible() -> binding.btnAdmin
            else -> sectionButton()
        }
        showMenu(GuideMenu.SETTINGS)
        if (returnToGuide && loaded != null) showGuide() else showBlank()
        rail.post { rail.requestFocus() }
    }

internal fun BrowseActivity.settingsChildCard(): View? = when {
        panes.isVpnVisible() -> panes.cardAdminVpn
        panes.isRefreshVisible() -> panes.cardAdminRefresh
        panes.isDeviceVisible() -> panes.cardAdminWeb
        panes.adminOrNull?.adminTools?.visibility == View.VISIBLE -> panes.cardAdminSetup
        panes.isAboutVisible() && settingsReturnCard != null -> settingsReturnCard
        else -> null
    }

internal fun BrowseActivity.goBackOneScreen() {
        if (localDbPull?.isActive == true) {
            cancelLocalDbPull()
            return
        }
        if (localDbHold) {
            localDbHold = false
            panes.adminOrNull?.localDbBlock?.visibility = View.GONE
            return
        }
        if (browseToolHost.isToolVisible()) {
            when (val tool = supportFragmentManager.findFragmentById(R.id.toolHost)) {
                is EpgEditsFragment -> tool.closeFromBrowseBack()
                is ParentalFragment, is SanitizeFragment -> {
                    val back = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK)
                    if (tool is ParentalFragment) {
                        if (!tool.dispatchKeyEvent(back)) browseToolHost.hideTool()
                    } else if (tool is SanitizeFragment) {
                        if (!tool.dispatchKeyEvent(back)) browseToolHost.hideTool()
                    }
                }
                else -> browseToolHost.hideTool()
            }
            return
        }
        val child = settingsChildCard()
        if (child != null) {
            showAdminPane(child)
            return
        }
        if (binding.blankPane.visibility == View.VISIBLE &&
            !panes.isAdminVisible() &&
            !panes.isAboutVisible()
        ) {
            finish()
            return
        }
        if (panes.isAdminVisible() || panes.isAboutVisible()) {
            backFromOverlay()
            return
        }
        if (binding.programPane.visibility == View.VISIBLE && focusIsIn(binding.programPane)) {
            clearGuideReturn()
            landOnOpened = false
            val slot = currentFocus?.tag as? ProgramGuideAdapter.Slot
            val row = slot?.row ?: 0
            if (railBrowse()) {
                showMenu(GuideMenu.CHANNELS)
                if (visibleChannels.isEmpty()) focusGroups() else focusReturnChannel(row)
            } else {
                showMenu(GuideMenu.GROUPS)
                armGroupFocus()
                focusGroups()
            }
            return
        }
        val onChannelPane = focusIsIn(binding.channelList) ||
            focusIsIn(binding.contentColumn) ||
            (
                binding.contentColumn.visibility == View.VISIBLE &&
                    !focusIsIn(binding.groupColumn) &&
                    !focusIsIn(binding.navRail) &&
                    !focusIsIn(binding.programPane)
                )
        if (onChannelPane) {
            landOnOpened = false
            rememberGroupScroll()
            if (!railBrowse() || binding.groupColumn.visibility != View.VISIBLE) {
                showMenu(GuideMenu.GROUPS)
            }
            armGroupFocus()
            focusGroups()
            binding.categoryList.post {
                val index = categoryAdapter.selectedPosition().coerceAtLeast(0)
                binding.categoryList.scrollToPosition(index)
            }
            return
        }
        if (touchPrimary &&
            com.olympus.iptv.ui.DeviceForm.isCompact(this) &&
            binding.groupColumn.visibility == View.VISIBLE &&
            guideMenu != GuideMenu.CHANNELS &&
            guideMenu != GuideMenu.PROGRAMS
        ) {
            moveTaskToBack(true)
            return
        }
        if (focusIsIn(binding.groupColumn) ||
            (binding.groupColumn.visibility == View.VISIBLE && !focusIsIn(binding.navRail))
        ) {
            showMenu(GuideMenu.SETTINGS)
            sectionButton().requestFocus()
            binding.navRail.post { flushGroupRefresh() }
        }
    }

internal fun BrowseActivity.showProviderLoginRejected() {
        val alreadyShown = binding.errorText.text == getString(R.string.provider_login_rejected) &&
            source?.liveCategories.isNullOrEmpty() &&
            source?.liveChannels.isNullOrEmpty()
        loadingFromDb = false
        source = LoadedPlaylist(liveCategories = emptyList(), liveChannels = emptyList())
        loaded = source
        visibleChannels.clear()
        showGuide()
        showLoading(false)
        binding.categoryList.visibility = View.INVISIBLE
        binding.channelList.visibility = View.INVISIBLE
        binding.errorText.visibility = View.VISIBLE
        binding.errorText.text = getString(R.string.provider_login_rejected)
        binding.programEmptyText.visibility = View.VISIBLE
        binding.programEmptyText.text = getString(R.string.provider_login_rejected)
        if (!alreadyShown) {
            com.olympus.iptv.AppLog.error("Guide", "Provider login was rejected; guide and EPG were not shown")
        }
    }

internal fun BrowseActivity.showGuide() {
        binding.btnAdmin.isSelected = false
        binding.btnAbout.isSelected = false
        panes.hideAllSettingPanes()
        if (welcomeHome()) {
            applyWelcomeHome()
            return
        }
        binding.blankPane.visibility = View.GONE
        binding.groupColumn.visibility = View.VISIBLE
        applyGuideColumns()
        paintFreshNav()
        updateGroupClock(force = true)
    }

internal fun BrowseActivity.paintParentalChip(locked: Int = activeConfig.groupPins.orEmpty().size) {
        if (!viewReady()) return
        binding.btnParental.text = if (locked > 0) {
            getString(R.string.parental_chip_count, locked)
        } else {
            getString(R.string.parental_chip)
        }
        panes.adminOrNull?.cardAdminParentalStatus?.text = getString(
            if (locked > 0) R.string.settings_locked else R.string.settings_unlocked
        )
    }

internal fun BrowseActivity.hostOnStop() {
        rememberGuideUi()
        (application as OlympusIptvApp).unwatchLineup(lineupWatch)
        AppTunnel.removeListener(vpnWatch)
        if (vpnReady()) vpnUi.stop()
        focusHandler.removeCallbacks(clockTick)
        focusHandler.removeCallbacks(welcomeClock)
        clearGuideReturn()
        runCatching { unregisterReceiver(systemClock) }.let { }
        if (previewReady()) previewCtl.release()
    }

internal fun BrowseActivity.hostOnDestroy() {
        foldDisplayListener?.let { listener ->
            runCatching {
                getSystemService(android.hardware.display.DisplayManager::class.java)
                    ?.unregisterDisplayListener(listener)
            }.let { }
        }
        foldDisplayListener = null
        com.olympus.iptv.portal.DashboardHost.removeUrlListener(dashboardUrls)
        runCatching { browseToolHost.release() }.let { }
        if (previewReady()) previewCtl.release()
        (application as OlympusIptvApp).quietCatalogRefresh = null
        refreshLoop = null
    }

internal fun BrowseActivity.adoptRemoteLineup() {
        val saved = playlist ?: return
        if (loaded == null || isDestroyed) return
        val app = application as OlympusIptvApp
        lifecycleScope.launch {
            val stored = withContext(Dispatchers.IO) { app.playlistStore.lineup(saved.id) }
            val stamp = withContext(Dispatchers.IO) { app.catalogDb.libraryStamp(saved.id) }
            if (isDestroyed || playlist?.id != saved.id) return@launch
            val lineupChanged = stored != activeConfig
            val stampChanged = stamp != seenLibraryStamp
            if (!lineupChanged && !stampChanged) {
                holdChannelId = null
                return@launch
            }
            if (lineupChanged) {
                app.stagedLineup = saved.id to stored
                activeConfig = stored
                epgRepo.useNameEpg(stored.nameEpg == true)
                renderedSection = null
            }
            val cards = binding.groupColumn.visibility == View.VISIBLE
            val guide = binding.contentColumn.visibility == View.VISIBLE
            if (guide) holdChannelId = holdChannelId ?: visibleFocusId()
            if (stampChanged) reloadRenamedGroups()
            if (!stampChanged && cards && loaded != null) render(restoreFocus = false, reloadChannels = guide)
            if (guide && !cards) showChannels()
        }
    }

internal fun BrowseActivity.hostOnStart() {
        (application as OlympusIptvApp).watchLineup(lineupWatch)
        if (!openingPlayer) adoptRemoteLineup()
        if (vpnReady()) vpnUi.start()
        AppTunnel.addListener(vpnWatch)
        showVpnStatus(AppTunnel.state)
        offerVpnConsent()
        com.olympus.iptv.portal.DashboardHost.addUrlListener(dashboardUrls)
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_DATE_CHANGED)
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(systemClock, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(systemClock, filter)
        }
        updateGroupClock(force = true)
        val delayMs = 60_000L - (System.currentTimeMillis() % 60_000L)
        focusHandler.postDelayed(clockTick, delayMs.coerceIn(1_000L, 60_000L))
    }

internal fun BrowseActivity.hostOnResume() {
        val app = application as OlympusIptvApp
        app.quietCatalogRefresh = {
            if (!isDestroyed) refreshPlaylist(quiet = true)
        }
        app.ensureCatalogRefreshLoop()
        reloadRenamedGroups()
        val returningFromPlayer = openingPlayer
        openingPlayer = false
        reloadFavorites()
        reloadRecent()
        flushGroupRefresh()
        GroupLock.purgeExpired()
        paintNowPlayingBar()
        if (com.olympus.iptv.BuildConfig.IS_MOBILE_BUILD) {
            lifecycleScope.launch(Dispatchers.IO) {
                com.olympus.iptv.vpn.AppTunnel.restore(this@hostOnResume)
                withContext(Dispatchers.Main) {
                    if (!isDestroyed) offerVpnConsent()
                }
            }
        }
        paintFreshCount()
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                runCatching { (application as OlympusIptvApp).catalogDb.restoreMemory() }.let { }
            }
            val store = (application as OlympusIptvApp).playlistStore
            val prefs = withContext(Dispatchers.IO) { store.devicePrefs() }
            pipGestures = withContext(Dispatchers.IO) { store.pipSwipeHome() }
            if (isDestroyed) return@launch
            var redraw = false
            if (prefs.hideEmptyGroups != hideEmptyGroups) {
                hideEmptyGroups = prefs.hideEmptyGroups
                redraw = true
            }
            if (prefs.guideDensity != guideDensity) {
                guideDensity = prefs.guideDensity
                syncProgramRowHeight()
            }
            if (redraw && source != null) render(restoreFocus = false, reloadChannels = false)
            updateGroupClock()
        }
        paintQueueChip()
        if (returningFromPlayer) {
            playerClosedAt = android.os.SystemClock.uptimeMillis()
            restorePlaybackFocus = true
            holdChannelId = returnChannelId
            val holdPreview = PlayerActivity.takePreviewReturn()
            binding.channelList.post {
                if (holdPreview && section == GuideSection.TV && !touchPrimary) {
                    val playing = (application as OlympusIptvApp).lastPlayed
                    if (playing != null &&
                        playing.kind == ContentKind.LIVE &&
                        playing.seriesId.isNullOrBlank() &&
                        playing.streamUrl.isNotBlank()
                    ) {
                        guideReturnChannel = playing
                        returnOnProgram = true
                    }
                }
                restoreAfterPlayer()
                restoreGuideUiIfPossible()
                maybeShowGuidePip()
                if (guideReturnChannel != null) scheduleReturnToFull()
                paintNowPlayingBar()
                adoptRemoteLineup()
            }
            return
        }
        restoreGuideUiIfPossible()
        val stagedPins = (application as OlympusIptvApp).stagedLineup?.takeIf { it.first == playlist?.id }?.second
        if (stagedPins != null && stagedPins.groupPins != activeConfig.groupPins) {
            activeConfig = stagedPins
            categoryAdapter.refreshDetails()
        }
        if (loaded != null && currentFocus == null && binding.groupColumn.visibility == View.VISIBLE && !landOnOpened) {
            focusGroups()
        } else if (binding.blankPane.visibility == View.VISIBLE && currentFocus == null) {
            focusWelcomeRail()
        }
    }

internal fun BrowseActivity.withTopWatched(rest: List<Category>): List<Category> {
        if (favoriteIds.isEmpty() || recentEntries.isEmpty()) return rest
        val top = Category(PlaylistLoader.TOP_WATCHED_ID, getString(R.string.top_watched), kind)
        return listOf(top) + rest
    }

internal fun BrowseActivity.resumeEntry(channel: Channel): WatchEntry? =
        if (!channel.seriesId.isNullOrBlank() && channel.streamUrl.isBlank()) {
            recentEntries.firstOrNull { it.seriesId == channel.seriesId && it.canResume() }
        } else {
            recentEntries.firstOrNull { it.channelId == channel.id && it.canResume() }
        }

internal fun BrowseActivity.hostDispatchKey(event: KeyEvent): Boolean {
        if (guideReturnChannel != null && event.action == KeyEvent.ACTION_DOWN) scheduleReturnToFull()
        if (browseToolHost.isToolVisible()) {
            when (val tool = supportFragmentManager.findFragmentById(R.id.toolHost)) {
                is ParentalFragment -> if (tool.dispatchKeyEvent(event)) return true
                is SanitizeFragment -> if (tool.dispatchKeyEvent(event)) return true
            }
        }
        if (onGroupPinKey(event)) return true
        if (onDialKey(event)) return true
        if (event.action == KeyEvent.ACTION_DOWN &&
            binding.blankPane.visibility == View.VISIBLE &&
            !focusIsIn(binding.navRail) &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
                event.keyCode == KeyEvent.KEYCODE_DPAD_UP ||
                event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
                event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER)
        ) {
            val target = sectionButton()
            target.isFocusable = true
            target.isFocusableInTouchMode = true
            if (target.requestFocus() || target.requestFocusFromTouch()) return true
        }
        if ((event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN || event.keyCode == KeyEvent.KEYCODE_DPAD_UP) &&
            focusIsIn(binding.channelList) &&
            section == GuideSection.TV &&
            visibleChannels.size > 40
        ) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0 && lowRamDevice) {
                com.olympus.iptv.ui.BackdropGlow.noteScroll()
            }
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                focusHandler.removeCallbacks(letterJumpHold)
                focusHandler.postDelayed(letterJumpHold, 1_200L)
            }
            if (event.action == KeyEvent.ACTION_UP) focusHandler.removeCallbacks(letterJumpHold)
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
            val focused = currentFocus
            val onPaneBack = focused === panes.deviceOrNull?.deviceBack ||
                focused === panes.vpnOrNull?.vpnBack ||
                focused === panes.refreshOrNull?.refreshBack ||
                focused === panes.adminOrNull?.adminToolsBack
            if (onPaneBack) {
                val child = settingsChildCard()
                if (child != null) {
                    showAdminPane(child)
                    return true
                }
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN &&
            (event.keyCode == KeyEvent.KEYCODE_BACK ||
                event.keyCode == KeyEvent.KEYCODE_ESCAPE ||
                event.keyCode == KeyEvent.KEYCODE_BUTTON_B)
        ) {
            if (PlayerActivity.consumeBrowseBack()) return true
            if (event.eventTime <= playerClosedAt + 300L) return true
            goBackOneScreen()
            return true
        }
        if (event.action == KeyEvent.ACTION_UP &&
            (event.keyCode == KeyEvent.KEYCODE_BACK ||
                event.keyCode == KeyEvent.KEYCODE_ESCAPE ||
                event.keyCode == KeyEvent.KEYCODE_BUTTON_B)
        ) {
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && focusIsIn(binding.navRail)) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (panes.isVpnVisible()) panes.vpnBack.requestFocus()
                    else if (panes.isAdminVisible()) {
                        val toolsBack = panes.adminRoot?.findViewById<View>(R.id.adminToolsBack)
                        if (toolsBack != null && toolsBack.visibility == View.VISIBLE && toolsBack.isShown) {
                            toolsBack.requestFocus()
                        } else {
                            panes.cardAdminRefresh.requestFocus()
                        }
                    }
                    else if (panes.isDeviceVisible()) panes.deviceBack.requestFocus()
                    else if (panes.isRefreshVisible()) panes.refreshNowCard.requestFocus()
                    else if (railBrowse()) {
                        when (currentFocus) {
                            binding.tabLive -> openSection(GuideSection.TV, moveFocus = true)
                            binding.tabVod -> openSection(GuideSection.MOVIES, moveFocus = true)
                            binding.tabShows -> openSection(GuideSection.SHOWS, moveFocus = true)
                            binding.navFresh -> openFreshBrowse()
                            else -> if (binding.groupColumn.visibility == View.VISIBLE) focusGroups()
                        }
                    }
                    else if (binding.groupColumn.visibility == View.VISIBLE) {
                        showMenu(GuideMenu.GROUPS)
                        focusGroups()
                    } else if (binding.contentColumn.visibility == View.VISIBLE) {
                        focusChannelPane()
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> return true
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    focusNav(1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    focusNav(-1)
                    return true
                }
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN &&
            section == GuideSection.TV &&
            guideMenu == GuideMenu.PROGRAMS &&
            binding.programPane.visibility == View.VISIBLE &&
            !focusIsIn(binding.programPane) &&
            !focusIsIn(binding.channelList) &&
            !focusIsIn(binding.navRail) &&
            event.keyCode in intArrayOf(
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_CENTER
            )
        ) {
            val row = visibleChannels.indexOfFirst { it.id == holdChannelId }.takeIf { it >= 0 } ?: 0
            focusProgram(row, currentProgramColumn(row))
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN &&
            focusIsIn(binding.channelList) &&
            selectedCategoryId == PlaylistLoader.FAVORITES_ID
        ) {
            val direction = favoriteMoveDirection(event)
            if (direction != null) {
                focusedChannel?.let { moveFavorite(it, direction) }
                return true
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN && focusIsIn(binding.programPane)) {
            val slot = currentFocus?.tag as? ProgramGuideAdapter.Slot
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (slot != null && slot.column > 0) {
                        focusProgram(slot.row, slot.column - 1)
                    } else if (slot != null && slot.column == 0) {
                        val nowStart = GuideMetrics.start(com.olympus.iptv.playlist.EpgUtils.now(), halfHourMs)
                        if (programAdapter.windowStart > nowStart) {
                            val prevStart = (programAdapter.windowStart - GuideMetrics.SPAN_MS).coerceAtLeast(nowStart)
                            programAdapter.setWindow(prevStart, GuideMetrics.end(prevStart))
                            programAdapter.scrollX = 0
                            buildProgramHeader()
                            scrollProgramGuide(0)
                            val ch = visibleChannels.getOrNull(slot.row)
                            val lastCol = if (ch != null) programAdapter.columnAt(ch, GuideMetrics.end(prevStart) - 60_000L) else 0
                            focusProgram(slot.row, lastCol)
                        } else {
                            landOnOpened = false
                            showMenu(GuideMenu.CHANNELS)
                            focusReturnChannel(slot.row)
                        }
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (slot != null) {
                        val count = programAdapter.columnCount(visibleChannels.getOrNull(slot.row))
                        if (slot.column + 1 < count) {
                            focusProgram(slot.row, slot.column + 1)
                        } else {
                            val nowStart = GuideMetrics.start(com.olympus.iptv.playlist.EpgUtils.now(), halfHourMs)
                            val maxStart = nowStart + 12L * 60L * 60L * 1000L
                            if (programAdapter.windowStart < maxStart) {
                                val nextStart = programAdapter.windowEnd
                                programAdapter.setWindow(nextStart, GuideMetrics.end(nextStart))
                                programAdapter.scrollX = 0
                                buildProgramHeader()
                                scrollProgramGuide(0)
                                focusProgram(slot.row, 0)
                            }
                        }
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    landOnOpened = false
                    if (slot != null) focusProgramAtTime(slot.row - 1, guideFocusTime(slot))
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    landOnOpened = false
                    if (slot != null) focusProgramAtTime(slot.row + 1, guideFocusTime(slot))
                    return true
                }
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN && focusIsIn(binding.channelList)) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    moveWithin(binding.channelList, channelStep(), channelHasMore())
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    moveWithin(binding.channelList, -channelStep(), false)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (!staysIn(binding.channelList, View.FOCUS_LEFT)) {
                        if (!(railBrowse() && guideMenu == GuideMenu.CHANNELS)) {
                            showMenu(GuideMenu.GROUPS)
                        }
                        focusGroups()
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (section == GuideSection.TV) {
                        val row = focusedChannelRow()
                        showMenu(GuideMenu.PROGRAMS)
                        focusCurrentProgram(row)
                        return true
                    }
                    if (!staysIn(binding.channelList, View.FOCUS_RIGHT)) {
                        moveWithin(binding.channelList, 1, channelHasMore())
                        return true
                    }
                }
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN && focusIsIn(binding.shortcutRow)) {
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (binding.homeContinue.visibility == View.VISIBLE) {
                    binding.homeContinuePlay.requestFocus()
                } else {
                    focusGroups()
                }
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && focusIsIn(binding.categoryList)) {
            val item = binding.categoryList.findContainingItemView(currentFocus ?: binding.categoryList)
            val pos = if (item == null) -1 else binding.categoryList.getChildAdapterPosition(item)
            val span = (binding.categoryList.layoutManager as? androidx.recyclerview.widget.GridLayoutManager)?.spanCount ?: CARD_SPAN
            val total = categoryAdapter.itemCount
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (pos < 0 || pos % span == 0) {
                        categoryAdapter.setSelected(null)
                        showMenu(GuideMenu.SETTINGS)
                        sectionButton().requestFocus()
                        binding.navRail.post { flushGroupRefresh() }
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    val last = total - 1
                    if (pos >= 0 && (pos % span == span - 1 || pos == last)) {
                        val category = categoryAdapter.categories().getOrNull(pos) ?: return true
                        selectCategory(category, true)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (pos >= 0 && total > 0) {
                        val nextPos = when {
                            pos + span < total -> pos + span
                            pos / span < (total - 1) / span -> total - 1
                            else -> -1
                        }
                        if (nextPos >= 0) {
                            binding.categoryList.scrollToPosition(nextPos)
                            binding.categoryList.post {
                                binding.categoryList.findViewHolderForAdapterPosition(nextPos)?.itemView?.requestFocus()
                            }
                        }

                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (pos in 0 until span) {
                        when {
                            binding.groupGenreRow.visibility == View.VISIBLE && binding.groupGenreChips.childCount > 0 -> {
                                categoryAdapter.setSelected(null)
                                binding.groupGenreChips.getChildAt(0)?.requestFocus()
                                return true
                            }
                            binding.homeContinue.visibility == View.VISIBLE -> {
                                categoryAdapter.setSelected(null)
                                binding.homeContinuePlay.requestFocus()
                                return true
                            }
                            binding.shortcutRow.visibility == View.VISIBLE -> {
                                categoryAdapter.setSelected(null)
                                binding.btnFavoritesSetup.requestFocus()
                                return true
                            }
                        }
                        return true
                    } else if (pos >= span) {
                        val prevPos = pos - span
                        binding.categoryList.scrollToPosition(prevPos)
                        binding.categoryList.post {
                            binding.categoryList.findViewHolderForAdapterPosition(prevPos)?.itemView?.requestFocus()
                        }
                        return true
                    }
                }
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN && panes.refreshRoot?.let { focusIsIn(it) } == true) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    when (currentFocus) {
                        panes.refreshIntervalCard -> panes.refreshNowCard.requestFocus()
                        panes.refreshNowCard -> panes.refreshBack.requestFocus()
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    when (currentFocus) {
                        panes.refreshBack -> panes.refreshNowCard.requestFocus()
                        panes.refreshNowCard -> panes.refreshIntervalCard.requestFocus()
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    showAdminPane(panes.cardAdminRefresh)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> return true
            }
        }
        if (rowSelectKey(event.keyCode) && focusIsIn(binding.categoryList)) {
            if (event.isLongPress) {
                val category = focusedCategory()
                if (category != null) offerGroupLock(category)
                groupHold = true
                return true
            }
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                event.startTracking()
                groupHold = false
            } else if (event.action == KeyEvent.ACTION_UP && groupHold) {
                groupHold = false
                return true
            }
        }
        if (rowSelectKey(event.keyCode) && focusOnGuideRow()) {
            if (event.isLongPress) {
                if (!rowLongPress) {
                    rowLongPress = true
                    showRowOptions()
                }
                return true
            }
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                event.startTracking()
                rowLongPress = false
            } else if (event.action == KeyEvent.ACTION_UP) {
                val held = rowLongPress
                rowLongPress = false
                if (held) return true
            }
        }
        if (event.action == KeyEvent.ACTION_DOWN && currentFocus == null &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_UP ||
                event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
                event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)
        ) {
            if (panes.isVpnVisible()) {
                panes.vpnBack.requestFocus()
            } else if (panes.isAdminVisible()) {
                panes.cardAdminRefresh.requestFocus()
            } else if (panes.isDeviceVisible()) {
                panes.deviceBack.requestFocus()
            } else if (panes.isRefreshVisible()) {
                panes.refreshNowCard.requestFocus()
            } else {
                focusGroups()
            }
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && settingsMoveStays(event.keyCode)) {
            return true
        }
        return passKey(event)
    }

internal fun BrowseActivity.settingsMoveStays(keyCode: Int): Boolean {
        val focused = currentFocus ?: return false
        val direction = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
            KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP
            KeyEvent.KEYCODE_DPAD_RIGHT -> View.FOCUS_RIGHT
            else -> return false
        }
        val pane = listOfNotNull(
            panes.adminRoot,
            panes.aboutRoot,
            panes.deviceRoot,
            panes.vpnRoot,
            panes.refreshRoot
        ).firstOrNull { it is android.view.ViewGroup && it.isShown && containsView(it, focused) }
            as? android.view.ViewGroup ?: return false
        val blocking = panes.adminOrNull?.localDbBlock
        if (blocking != null && blocking.isShown && containsView(blocking, focused)) return true
        val focusRect = pane.descendantRect(focused)
        return !pane.hasFocusableToward(focused, focusRect, direction)
    }

private fun android.view.ViewGroup.descendantRect(child: View): android.graphics.Rect {
        val rect = android.graphics.Rect()
        child.getDrawingRect(rect)
        offsetDescendantRectToMyCoords(child, rect)
        return rect
    }

private fun android.view.ViewGroup.hasFocusableToward(
    focused: View,
    focusRect: android.graphics.Rect,
    direction: Int
): Boolean {
        fun walk(view: View): Boolean {
            if (view === focused) return false
            if (view !== this && view.isFocusable && view.isShown) {
                val rect = android.graphics.Rect()
                view.getDrawingRect(rect)
                offsetDescendantRectToMyCoords(view, rect)
                if (rect.width() > 0 && rect.height() > 0 && rect.isToward(focusRect, direction)) return true
            }
            if (view is android.view.ViewGroup) {
                for (index in 0 until view.childCount) {
                    if (walk(view.getChildAt(index))) return true
                }
            }
            return false
        }
        return walk(this)
    }

private fun android.graphics.Rect.isToward(focus: android.graphics.Rect, direction: Int): Boolean =
        when (direction) {
            View.FOCUS_DOWN -> top >= focus.bottom - 8
            View.FOCUS_UP -> bottom <= focus.top + 8
            View.FOCUS_RIGHT -> left >= focus.right - 8
            else -> false
        }

internal fun BrowseActivity.containsView(root: View, child: View?): Boolean {
        var current = child
        while (current != null) {
            if (current === root) return true
            current = current.parent as? View
        }
        return false
    }

internal fun BrowseActivity.staysIn(list: View, direction: Int): Boolean {
        val focused = currentFocus ?: return false
        val next = focused.focusSearch(direction) ?: return false
        return containsView(list, next)
    }

internal fun BrowseActivity.moveWithin(list: androidx.recyclerview.widget.RecyclerView, direction: Int, moreBelow: Boolean) {
        val count = list.adapter?.itemCount ?: 0
        if (count == 0) return
        val holder = currentFocus?.let { list.findContainingViewHolder(it) }
        val current = holder?.bindingAdapterPosition?.takeIf { it != androidx.recyclerview.widget.RecyclerView.NO_POSITION } ?: 0
        val focusId = currentFocus?.id ?: View.NO_ID
        val nextIndex = current + direction
        if (direction > 0 && nextIndex >= count) {
            if (moreBelow && list === binding.channelList) {
                pendingChannelFocus = count
                pendingChannelFocusId = focusId
                pendingGuideFocus = false
                loadGroupPage(reset = false)
            }
            return
        }
        if (nextIndex < 0) return
        if (moreBelow && list === binding.channelList && nextIndex >= count - pagePrefetchRemain(selectedCategoryId)) {
            loadGroupPage(reset = false)
        }
        focusRowAt(list, nextIndex, focusId)
    }

internal fun BrowseActivity.paintQueueChip() {
        val saved = playlist ?: return
        lifecycleScope.launch {
            val count = withContext(Dispatchers.IO) {
                (application as OlympusIptvApp).playlistStore.queue(saved.id).size
            }
            if (isDestroyed) return@launch
            binding.btnQueue.text = if (count > 0) {
                getString(R.string.queue_chip_count, count)
            } else {
                getString(R.string.nav_queue)
            }
        }
    }

internal fun BrowseActivity.enlargeTouchChips() {
        if (!touchPrimary) return
        val density = resources.displayMetrics.density
        val compact = com.olympus.iptv.ui.DeviceForm.isCompact(this)
        val min = (48 * density).toInt()
        val padH = ((if (compact) 10 else 16) * density).toInt()
        listOf(
            binding.btnFavoritesSetup, binding.btnQueue, binding.btnFresh,
            binding.btnRemind, binding.btnParental, binding.btnLastGroup,
            binding.mobileTabLive, binding.mobileTabMovies, binding.mobileTabShows,
            binding.mobileBack, binding.mobileAdmin, binding.mobileAbout, binding.mobileSearch,
            binding.mobileCast, binding.groupsSearch,
            binding.bottomTabLive, binding.bottomTabMovies, binding.bottomTabShows,
            binding.bottomTabLibrary, binding.bottomTabAdmin
        ).forEach { chip ->
            chip.minHeight = min
            chip.setPadding(padH, chip.paddingTop, padH, chip.paddingBottom)
            chip.isFocusableInTouchMode = false
        }
        if (compact) {
            binding.btnFavoritesSetup.text = getString(R.string.favorites_setup_short)
            binding.btnFresh.text = getString(R.string.nav_fresh_short)
            binding.shortcutRow.layoutParams = binding.shortcutRow.layoutParams.apply {
                height = (56 * density).toInt()
            }
            binding.groupGenreRow.layoutParams = binding.groupGenreRow.layoutParams.apply {
                height = (48 * density).toInt()
            }
            binding.shortcutRow.isHorizontalFadingEdgeEnabled = true
            binding.groupGenreRow.isHorizontalFadingEdgeEnabled = true
            binding.shortcutRow.setFadingEdgeLength((24 * density).toInt())
            binding.groupGenreRow.setFadingEdgeLength((24 * density).toInt())
            val listPad = (48 * density).toInt()
            binding.channelList.clipToPadding = false
            binding.channelList.setPadding(
                binding.channelList.paddingLeft,
                binding.channelList.paddingTop,
                binding.channelList.paddingRight,
                listPad
            )
            binding.categoryList.clipToPadding = false
            binding.categoryList.setPadding(
                binding.categoryList.paddingLeft,
                binding.categoryList.paddingTop,
                binding.categoryList.paddingRight,
                listPad
            )
        }
    }

internal fun BrowseActivity.welcomeHome(): Boolean =
        railBrowse() && guideMenu != GuideMenu.CHANNELS && guideMenu != GuideMenu.PROGRAMS

internal fun BrowseActivity.paintWelcomeClock() {
        if (!viewReady() || binding.blankPane.visibility != View.VISIBLE) return
        val now = java.util.Date()
        binding.welcomeDate.text = welcomeDateFormat.format(now)
        binding.welcomeTime.text = welcomeTimeFormat.format(now)
        if (!focusIsIn(binding.navRail)) focusWelcomeRail()
    }

internal fun BrowseActivity.applyWelcomeHome() {
        binding.navRail.visibility = View.VISIBLE
        binding.navDivider.visibility = View.VISIBLE
        binding.groupColumn.visibility = View.GONE
        binding.contentDivider.visibility = View.GONE
        binding.contentColumn.visibility = View.GONE
        binding.programPane.visibility = View.GONE
        binding.previewCard.visibility = View.GONE
        if (previewReady()) previewCtl.pause()
        panes.hideAllSettingPanes()
        binding.blankPane.visibility = View.VISIBLE
        binding.tabLive.isSelected = false
        binding.tabVod.isSelected = false
        binding.tabShows.isSelected = false
        binding.navFresh.isSelected = false
        binding.mobileTopBar.visibility = View.GONE
        binding.mobileBottomTabs.visibility = View.GONE
        focusHandler.removeCallbacks(welcomeClock)
        paintWelcomeClock()
        focusHandler.postDelayed(welcomeClock, 1_000L)
        focusWelcomeRail()
    }

internal fun BrowseActivity.focusWelcomeRail() {
        if (!viewReady() || isDestroyed || binding.blankPane.visibility != View.VISIBLE) return
        if (binding.groupPin.visibility != View.VISIBLE &&
            binding.groupPinWrong.visibility != View.VISIBLE &&
            binding.guideShell.descendantFocusability == ViewGroup.FOCUS_BLOCK_DESCENDANTS
        ) {
            binding.guideShell.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        binding.navRail.isFocusable = false
        binding.navRail.isFocusableInTouchMode = false
        if (focusIsIn(binding.navRail)) return
        val target = sectionButton()
        target.isFocusable = true
        target.isFocusableInTouchMode = true
        val gained = target.requestFocus() || target.requestFocusFromTouch()
        if (!gained && !welcomeFocusLogged) {
            welcomeFocusLogged = true
            com.olympus.iptv.AppLog.info(
                "Guide",
                "Welcome menu did not take focus touch=${target.isInTouchMode} block=${binding.guideShell.descendantFocusability}"
            )
        }
    }

internal fun BrowseActivity.applyGuideColumns() {
        if (welcomeHome()) {
            applyWelcomeHome()
            return
        }
        focusHandler.removeCallbacks(welcomeClock)
        binding.blankPane.visibility = View.GONE
        if (railBrowse()) {
            binding.mobileTopBar.visibility = View.GONE
            binding.mobileBottomTabs.visibility = View.GONE
        }
        val live = section == GuideSection.TV
        val full = guideMenu == GuideMenu.CHANNELS || guideMenu == GuideMenu.PROGRAMS
        val showSettings = !full
        val tablet = touchPrimary && !com.olympus.iptv.ui.DeviceForm.isCompact(this)
        val phoneCards = touchPrimary && com.olympus.iptv.ui.DeviceForm.isCompact(this)
        val stacked = phoneCards && com.olympus.iptv.ui.DeviceForm.isPortrait(this)
        val phoneChrome = phoneCards
        val titanRails = !phoneChrome && guideMenu == GuideMenu.CHANNELS
        val immersiveGuide = railBrowse() && live && guideMenu == GuideMenu.PROGRAMS
        val showGroups = !immersiveGuide && (titanRails || !full || tablet)
        val showChannels = full

        val tabletPortrait = tablet && com.olympus.iptv.ui.DeviceForm.isPortrait(this)
        val showPrograms = live && full && !phoneChrome && !tabletPortrait
        setNavExpanded(true)
        val blockChannels = live && guideMenu == GuideMenu.PROGRAMS && !phoneChrome
        channelAdapter.guideRowsFocusable = !blockChannels
        binding.channelList.descendantFocusability = if (blockChannels) {
            ViewGroup.FOCUS_BLOCK_DESCENDANTS
        } else {
            ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        channelAdapter.paintRowFocus(binding.channelList)
        val row = binding.guideRow
        val reshape = binding.groupColumn.visibility != (if (showGroups) View.VISIBLE else View.GONE) ||
            binding.contentColumn.visibility != (if (showChannels) View.VISIBLE else View.GONE) ||
            binding.programPane.visibility != (if (showPrograms) View.VISIBLE else View.GONE)
        if (!phoneChrome && !lowRamDevice && reshape && row.isLaidOut && !skipGuideTransition) {
            TransitionManager.beginDelayedTransition(row, AutoTransition().apply { duration = 180 })
        }
        skipGuideTransition = false
        if (showGroups) {
            binding.groupColumn.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            binding.categoryList.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        val showRail = !immersiveGuide && (railBrowse() || (showSettings && !phoneChrome))
        binding.mobileTopBar.visibility = if (phoneChrome) View.VISIBLE else View.GONE
        binding.mobileBottomTabs.visibility = View.GONE
        binding.navRail.visibility = if (showRail) View.VISIBLE else View.GONE
        binding.navDivider.visibility = if (showRail) View.VISIBLE else View.GONE
        if (!showGroups && focusIsIn(binding.groupColumn)) binding.groupColumn.clearFocus()
        binding.groupColumn.visibility = if (showGroups) View.VISIBLE else View.GONE
        binding.shortcutRow.visibility = if (showGroups && live) View.VISIBLE else View.GONE
        binding.btnFresh.visibility = View.GONE
        binding.groupGenreRow.visibility = if (showGroups && live) View.VISIBLE else View.GONE
        binding.groupPills.visibility = if (stacked && showChannels) View.VISIBLE else View.GONE
        if (stacked && showChannels) syncGroupPills()
        binding.contentDivider.visibility = if (showGroups && showChannels) View.VISIBLE else View.GONE
        binding.contentColumn.visibility = if (showChannels) View.VISIBLE else View.GONE
        binding.programPane.visibility = if (showPrograms) View.VISIBLE else View.GONE
        if (touchPrimary) {
            if (showPrograms) {
                syncProgramRowHeight()
            } else if (channelAdapter.guideRowHeight != 0) {
                channelAdapter.guideRowHeight = 0
                if (channelAdapter.itemCount > 0) {
                    channelAdapter.notifyItemRangeChanged(0, channelAdapter.itemCount)
                }
            }
        }
        if (phoneChrome) {
            val pinOpen = binding.groupPin.visibility == View.VISIBLE ||
                binding.groupPinWrong.visibility == View.VISIBLE
            val settingsOpen = panes.isAdminVisible() ||
                panes.isAboutVisible() ||
                panes.isRefreshVisible() ||
                panes.isVpnVisible() ||
                panes.isDeviceVisible()
            val backVisible = full || pinOpen || settingsOpen
            binding.mobileBack.visibility = if (backVisible) View.VISIBLE else View.GONE
            val narrow = com.olympus.iptv.ui.DeviceForm.windowWidthDp(this) < 400
            binding.mobileCast.visibility = if (backVisible && narrow) View.GONE else View.VISIBLE
            binding.mobileSectionRow.visibility = View.GONE
            binding.mobileTitle.text = when {
                panes.isAdminVisible() -> getString(R.string.nav_admin)
                panes.isAboutVisible() -> getString(R.string.nav_about)
                full && selectedCategoryName.isNotBlank() -> selectedCategoryName
                live -> getString(R.string.nav_tv)
                freshBrowse -> getString(R.string.nav_fresh)
                section == GuideSection.MOVIES -> getString(R.string.vod)
                section == GuideSection.SHOWS -> getString(R.string.nav_shows)
                else -> getString(R.string.rail_title)
            }
            paintBottomTabs()
            paintMobileSettingsChips()
        } else {
            binding.mobileSectionRow.visibility = View.GONE
        }
        paintHomeContinue()
        paintNowPlayingBar()
        if (touchPrimary) {
            binding.groupsFilter.visibility = if (showGroups) View.VISIBLE else View.GONE
        }
        (binding.categoryList.layoutManager as? androidx.recyclerview.widget.GridLayoutManager)?.let { glm ->
            val desired = if (titanRails) 1 else com.olympus.iptv.ui.DeviceForm.categoryColumns(this)
            if (glm.spanCount != desired) {
                glm.spanCount = desired
                binding.categoryList.recycledViewPool.clear()
                binding.categoryList.invalidateItemDecorations()
                if (categoryAdapter.itemCount > 0) {
                    categoryAdapter.notifyItemRangeChanged(0, categoryAdapter.itemCount)
                }
                binding.categoryList.requestLayout()
            }
        }
        val content = binding.contentColumn.layoutParams as LinearLayout.LayoutParams
        val programs = binding.programPane.layoutParams as LinearLayout.LayoutParams
        val density = resources.displayMetrics.density
        binding.channelList.setHasFixedSize(!phoneCards)
        val textRows = !phoneChrome
        if (categoryAdapter.textOnly != textRows) {
            categoryAdapter.textOnly = textRows
            if (categoryAdapter.itemCount > 0) {
                categoryAdapter.notifyItemRangeChanged(0, categoryAdapter.itemCount)
            }
        }
        binding.channelHeader.visibility = View.VISIBLE
        if (titanRails) {
            val groups = binding.groupColumn.layoutParams as LinearLayout.LayoutParams
            val groupWidth = ((if (!tablet) 188 else if (com.olympus.iptv.ui.DeviceForm.windowWidthDp(this) < 900) 200 else 260) * density).toInt()
            if (groups.width != groupWidth || groups.weight != 0f) {
                groups.width = groupWidth
                groups.weight = 0f
                binding.groupColumn.layoutParams = groups
            }
            if (showPrograms) {
                if (programs.width != 0 || programs.weight != 1f) {
                    programs.width = 0
                    programs.weight = 1f
                    binding.programPane.layoutParams = programs
                }
            } else if (content.width != 0 || content.weight != 1f) {
                content.width = 0
                content.weight = 1f
                binding.contentColumn.layoutParams = content
            }
            alignGroupRail()
            if (!railSurfacesPainted) {
                binding.groupColumn.setBackgroundColor(getColor(R.color.nav_rail))
                binding.contentColumn.setBackgroundColor(getColor(R.color.bg_elevated))
                railSurfacesPainted = true
            }
            binding.shortcutRow.visibility = View.GONE
            binding.groupGenreRow.visibility = View.GONE
            binding.groupsHeader.visibility = View.GONE
            binding.groupsFilter.visibility = View.GONE
            binding.nowPlayingBar.visibility = View.GONE
            binding.homeContinue.visibility = View.GONE
            binding.channelFinder.visibility = View.GONE
            paintNowPlayingBar()
        } else {
            val topPad = (18 * density).toInt()
            val bottomPad = (12 * density).toInt()
            binding.groupColumn.setPadding(0, topPad, 0, bottomPad)
            binding.groupsHeader.visibility = View.VISIBLE
            if (railSurfacesPainted) {
                binding.groupColumn.background = null
                binding.contentColumn.background = null
                railSurfacesPainted = false
            }
            binding.channelFinder.visibility = View.GONE
            if (binding.homeContinue.tag != null) binding.homeContinue.visibility = View.VISIBLE
            if (tablet && showGroups && showChannels) {
                val groups = binding.groupColumn.layoutParams as LinearLayout.LayoutParams
                val width = (260 * density).toInt()
                if (groups.width != width || groups.weight != 0f) {
                    groups.width = width
                    groups.weight = 0f
                    binding.groupColumn.layoutParams = groups
                }
            } else if (showGroups) {
                val groups = binding.groupColumn.layoutParams as LinearLayout.LayoutParams
                if (groups.width != 0 || groups.weight != 1f) {
                    groups.width = 0
                    groups.weight = 1f
                    binding.groupColumn.layoutParams = groups
                }
            }
            val nextContentW = if (showChannels && showPrograms) ((if (phoneCards) 150 else 220) * density).toInt() else 0
            val nextContentWeight = if (showChannels && !showPrograms) 1f else 0f
            if (content.width != nextContentW || content.weight != nextContentWeight) {
                content.width = nextContentW
                content.weight = nextContentWeight
                binding.contentColumn.layoutParams = content
            }
            val nextProgramsWeight = if (showChannels && showPrograms) 1f else 0f
            if (programs.width != 0 || programs.weight != nextProgramsWeight) {
                programs.width = 0
                programs.weight = nextProgramsWeight
                binding.programPane.layoutParams = programs
            }
        }
        if (showPrograms && !phoneChrome) {
            val preview = binding.previewCard.layoutParams as LinearLayout.LayoutParams
            if (preview.width != LinearLayout.LayoutParams.MATCH_PARENT ||
                preview.height != LinearLayout.LayoutParams.WRAP_CONTENT ||
                preview.weight != 0f
            ) {
                preview.width = LinearLayout.LayoutParams.MATCH_PARENT
                preview.height = LinearLayout.LayoutParams.WRAP_CONTENT
                preview.weight = 0f
                binding.previewCard.layoutParams = preview
            }
            if (binding.previewCard.visibility != View.VISIBLE) {
                binding.previewCard.visibility = View.VISIBLE
            }
        } else if (binding.previewCard.visibility != View.GONE) {
            binding.previewCard.visibility = View.GONE
            if (previewReady()) previewCtl.pause()
        }
        styleGuideHeader()
        applyChannelLayout()
        if (showPrograms && !deferProgramGuide) {
            if (full) fitChannelColumn()
            ensureProgramGuide()
            if (epgReady()) epgCtl.syncChannelOffset()
        } else if (!deferProgramGuide && epgReady()) {
            epgCtl.syncChannelOffset()
        }
    }

internal fun BrowseActivity.hidePreviewChrome() {
        binding.groupPills.visibility = View.GONE
        binding.previewCard.visibility = View.GONE
        if (previewReady()) previewCtl.pause()
    }

internal fun BrowseActivity.enterAiringProgram() {
        if (section != GuideSection.TV) return
        openStamp += 1
        channelsStamp = -1
        landOnOpened = true
        openFocusTries = 0
        skipGuideTransition = true
        if (guideMenu != GuideMenu.PROGRAMS) {
            previousMenu = guideMenu
            guideMenu = GuideMenu.PROGRAMS
        }
        applyGuideColumns()
        if (visibleChannels.isEmpty()) showChannels()
    }

internal fun BrowseActivity.openFullGuide() {
        openStamp += 1
        channelsStamp = -1
        landOnOpened = true
        openFocusTries = 0
        skipGuideTransition = true
        binding.categoryList.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        binding.groupColumn.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        if (focusIsIn(binding.categoryList)) currentFocus?.clearFocus()

        if (guideMenu != GuideMenu.CHANNELS) previousMenu = guideMenu
        guideMenu = GuideMenu.CHANNELS
        applyGuideColumns()
        focusOpenedGuide()
    }

internal fun BrowseActivity.waitingOnGuide(): Boolean {
        val channel = visibleChannels.firstOrNull() ?: return false
        if (programAdapter.programsFor(channel.id) != null) return false
        val slot = currentFocus?.tag as? ProgramGuideAdapter.Slot ?: return false
        return slot.row == 0 && focusIsIn(binding.programPane)
    }

internal fun BrowseActivity.previewWaitingOnGuide(channel: Channel): Boolean {
        if (section != GuideSection.TV) return false
        if (com.olympus.iptv.data.NameStrip.hasAiringListing(
                channel,
                programAdapter.programsFor(channel.id).orEmpty()
            )
        ) {
            return false
        }
        if (guideJob?.isActive == true) return true
        return programAdapter.programsFor(channel.id) == null
    }

internal fun BrowseActivity.queuePreview(channel: Channel) {
        if (guideReturnChannel != null) return
        if (previewWaitingOnGuide(channel)) return
        previewCtl.queue(channel, liveSection = section == GuideSection.TV)
    }

internal fun BrowseActivity.scheduleReturnToFull() {
        if (guideReturnChannel == null) return
        focusHandler.removeCallbacks(returnToFull)
        focusHandler.postDelayed(returnToFull, 5_000L)
    }

internal fun BrowseActivity.clearGuideReturn() {
        guideReturnChannel = null
        focusHandler.removeCallbacks(returnToFull)
    }

internal fun BrowseActivity.resumeHeldLive() {
        val channel = guideReturnChannel ?: return
        if (isDestroyed || openingPlayer) return
        if (section != GuideSection.TV || binding.programPane.visibility != View.VISIBLE) {
            clearGuideReturn()
            return
        }
        if (binding.groupPin.visibility == View.VISIBLE || browseToolHost.isToolVisible()) {
            scheduleReturnToFull()
            return
        }
        guideReturnChannel = null
        focusHandler.removeCallbacks(returnToFull)
        play(channel)
        if (!openingPlayer) {
            guideReturnChannel = channel
            scheduleReturnToFull()
        }
    }

internal fun BrowseActivity.startPreview(channel: Channel) {
        previewCtl.start(channel)
    }

internal fun BrowseActivity.handOffPreview(channel: Channel) {
        previewCtl.handOff(channel)
    }

internal fun BrowseActivity.stopPreview() {
        previewCtl.stop()
    }

internal fun BrowseActivity.openProgramGuide() {
        if (section != GuideSection.TV) return
        val row = focusedChannelRow()
        showMenu(GuideMenu.PROGRAMS)
        binding.programList.post {
            syncProgramRowHeight()
            positionNowLine(programAdapter.scrollX)
            focusProgram(row, currentProgramColumn(row))
        }
    }

internal fun BrowseActivity.offerReminder(channel: Channel) {
        val saved = playlist ?: return
        val ready = reminderTarget(channel)
        if (ready != null) {
            val number = visibleChannels.indexOfFirst { it.id == channel.id }.let { if (it >= 0) it + 1 else channel.number ?: 1 }
            RemindPrompt.show(this, saved.id, channel, number, ready)
            return
        }
        lifecycleScope.launch {
            val epg = withContext(Dispatchers.IO) {
                (application as OlympusIptvApp).epgRepository.nowNext(saved, channel)
            }
            if (isDestroyed) return@launch
            rememberEpg(channel.id, epg)
            val now = EpgUtils.now()
            val program = epg.next?.takeIf { it.startMillis > now } ?: epg.now?.takeIf { it.startMillis > now }
            if (program == null) {
                Toast.makeText(screen(), R.string.remind_none, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val number = visibleChannels.indexOfFirst { it.id == channel.id }.let { if (it >= 0) it + 1 else channel.number ?: 1 }
            RemindPrompt.show(screen(), saved.id, channel, number, program)
        }
    }

internal fun BrowseActivity.reminderTarget(channel: Channel): EpgProgram? {
        val now = EpgUtils.now()
        val slot = currentFocus?.tag as? ProgramGuideAdapter.Slot
        val focused = if (slot != null && visibleChannels.getOrNull(slot.row)?.id == channel.id) {
            programAdapter.programAt(channel.id, slot.column)
        } else {
            null
        }
        if (focused != null && focused.startMillis > now) return focused
        programAdapter.programsFor(channel.id).orEmpty().firstOrNull { it.startMillis > now }?.let { return it }
        val known = epgCache[channel.id]
        return known?.next?.takeIf { it.startMillis > now } ?: known?.now?.takeIf { it.startMillis > now }
    }

internal fun BrowseActivity.ensureProgramGuide() {
        if (!guideReady()) return
        if (programAdapter.windowEnd <= programAdapter.windowStart) {
            val now = com.olympus.iptv.playlist.EpgUtils.now()
            val start = GuideMetrics.start(now, halfHourMs)
            programAdapter.setWindow(start, GuideMetrics.end(start))
            programAdapter.scrollX = 0
        }
        val listW = binding.programList.width.takeIf { it > 0 }
            ?: (resources.displayMetrics.widthPixels - (binding.contentColumn.layoutParams.width.takeIf { it > 0 } ?: (280 * resources.displayMetrics.density).toInt()))
        val resized = programAdapter.setViewportWidth(listW)
        val drawn = browseModel.state.value
        val stale = drawn.epgWindowStart != programAdapter.windowStart ||
            drawn.epgWindowEnd != programAdapter.windowEnd
        if (resized || stale || binding.programHeader.childCount == 0) {
            buildProgramHeader()
        }
        syncProgramRowHeight()
        programAdapter.submit(visibleChannels)
        loadVisibleGuidePrograms()
        val rowsReady = programAdapter.rowHeight > 0 &&
            channelAdapter.guideRowHeight == programAdapter.rowHeight &&
            binding.programList.childCount > 0
        if (rowsReady) {
            positionNowLine(programAdapter.scrollX)
            if (epgReady()) epgCtl.syncChannelOffset() else lockGuideRows()
        } else {
            binding.programList.post {
                syncProgramRowHeight()
                positionNowLine(programAdapter.scrollX)
                if (epgReady()) epgCtl.syncChannelOffset() else lockGuideRows(force = true)
            }
        }
    }

internal fun BrowseActivity.syncProgramGuide() {
        if (section == GuideSection.TV && binding.programPane.visibility == View.VISIBLE) {
            fitChannelColumn()
            ensureProgramGuide()
        }
        focusOpenedGuide()
    }

internal fun BrowseActivity.loadVisibleGuidePrograms() {
        if ((application as OlympusIptvApp).credentialsInvalid(playlist?.id)) return
        if (section != GuideSection.TV || binding.programPane.visibility != View.VISIBLE) return
        val channels = guideWindowChannels(includeBackground = false)
        if (channels.isEmpty()) return
        val stamp = "${epgRepo.guideLinkEpoch()}:" + channels.joinToString(",") { it.id }
        val waiting = channels.filter { channel ->
            channel.kind == ContentKind.LIVE && programAdapter.programsFor(channel.id).isNullOrEmpty()
        }
        if (waiting.isEmpty()) {
            guideEpgStamp = stamp
            preloadGuideAhead()
            return
        }
        if (waiting.all { it.id in guideEpgBusy }) return
        guideEpgStamp = stamp
        loadGuidePrograms(channels)
        preloadGuideAhead()
    }

internal fun BrowseActivity.guideWindowChannels(includeBackground: Boolean): List<Channel> {
        if (visibleChannels.isEmpty()) return emptyList()
        val layout = binding.channelList.layoutManager as? LinearLayoutManager
        val first = layout?.findFirstVisibleItemPosition()?.takeIf { it >= 0 } ?: 0
        val last = layout?.findLastVisibleItemPosition()?.takeIf { it >= 0 }
            ?: visibleChannels.lastIndex.coerceAtMost(7)
        val phoneLive = touchPrimary && com.olympus.iptv.ui.DeviceForm.isCompact(this)
        val ahead = if (includeBackground) {
            GuideLookahead.backgroundCount(touchPrimary)
        } else {
            GuideLookahead.aheadCount(touchPrimary, phoneLive)
        }
        val end = GuideLookahead.endIndex(last, visibleChannels.size, ahead)
        if (end < 0) return visibleChannels.filter { it.kind == ContentKind.LIVE }.take(ahead)
        val start = first.coerceAtLeast(0).coerceAtMost(end)
        return visibleChannels.subList(start, end + 1).filter { it.kind == ContentKind.LIVE }
    }

internal fun BrowseActivity.preloadGuideAhead() {
        if (section != GuideSection.TV) return
        val phoneLive = touchPrimary && com.olympus.iptv.ui.DeviceForm.isCompact(this)
        if (binding.programPane.visibility != View.VISIBLE && !phoneLive) return
        if ((application as OlympusIptvApp).playbackHoldsDevice()) return
        val saved = playlist ?: return
        val live = visibleChannels.filter { it.kind == ContentKind.LIVE }
        if (live.isEmpty()) return
        val layout = binding.channelList.layoutManager as? LinearLayoutManager
        val last = layout?.findLastVisibleItemPosition() ?: -1
        val from = (last + 1).coerceAtLeast(0)
        val range = GuideLookahead.slice(live.size, from, GuideLookahead.backgroundCount(touchPrimary))
        if (range.isEmpty()) return
        val ahead = live.slice(range).filter { channel ->
            if (phoneLive) {
                !hasReadyEpg(channel.id) && channel.seriesId.isNullOrBlank()
            } else {
                programAdapter.programsFor(channel.id).isNullOrEmpty() && channel.id !in guideEpgBusy
            }
        }
        if (ahead.isEmpty()) return
        guideLookaheadJob?.cancel()
        val generation = channelQuery
        guideLookaheadJob = lifecycleScope.launch(Dispatchers.IO) {
            val rows = ArrayList<Pair<Channel, List<com.olympus.iptv.data.EpgProgram>>>()
            for (batch in ahead.chunked(80)) {
                if (!isActive || isDestroyed || generation != channelQuery) return@launch
                if ((application as OlympusIptvApp).playbackHoldsDevice()) return@launch
                val pulled = runCatching { epgRepo.fillVisible(saved, batch) }.getOrDefault(emptyMap())
                for (channel in batch) {
                    val programs = pulled[channel.id].orEmpty()
                    if (programs.isNotEmpty()) rows.add(channel to programs)
                }
            }
            if (rows.isEmpty() || !isActive || isDestroyed || generation != channelQuery) return@launch
            withContext(Dispatchers.Main) {
                if (isDestroyed) return@withContext
                if (phoneLive) {
                    for ((channel, programs) in rows) {
                        rememberEpg(channel.id, com.olympus.iptv.playlist.EpgUtils.nowNext(programs))
                        channelAdapter.notifyEpgChanged(channel.id)
                    }
                } else {
                    showGuideListings(saved.id, rows)
                }
            }
        }
    }

internal fun BrowseActivity.nameOnlyGuideGroup(): Boolean {
        if (section != GuideSection.TV) return false
        val count = groupCounts[selectedCategoryId] ?: 0
        return count >= LARGE_LIVE_GROUP
    }

internal fun BrowseActivity.armEpgRefresh(): Int {
        val token = ++epgStatusToken
        val host = binding.epgRefreshStatus
        epgStatusShow?.let { host.removeCallbacks(it) }
        val reveal = Runnable {
            if (token != epgStatusToken || isDestroyed) return@Runnable
            host.visibility = View.VISIBLE
        }
        epgStatusShow = reveal
        host.postDelayed(reveal, 400L)
        return token
    }

internal fun BrowseActivity.showGuideListings(
        playlistId: String,
        rows: List<Pair<Channel, List<com.olympus.iptv.data.EpgProgram>>>
    ) {
        if (rows.isEmpty() || isDestroyed) return
        if ((application as OlympusIptvApp).credentialsInvalid(playlistId)) return
        val local = com.olympus.iptv.playlist.ShowGuide.dressLocal(playlistId, rows)
        val painted = ArrayList<String>(local.size)
        for ((channel, display) in local) {
            if (display.isEmpty() && !programAdapter.programsFor(channel.id).isNullOrEmpty()) {
                guideEpgBusy.remove(channel.id)
                continue
            }
            rememberEpg(channel.id, com.olympus.iptv.playlist.EpgUtils.nowNext(display))
            programAdapter.put(channel.id, display)
            guideEpgBusy.remove(channel.id)
            painted.add(channel.id)
        }
        if (painted.isNotEmpty()) programAdapter.redrawChannels(painted)
        lifecycleScope.launch(Dispatchers.IO) {
            val startedNs = System.nanoTime()
            val filled = fillGuideDescriptions(playlistId, rows)
            val dressed = com.olympus.iptv.playlist.ShowGuide.decorate(
                (application as OlympusIptvApp).catalogDb,
                playlistId,
                filled
            )
            if (com.olympus.iptv.BuildConfig.DEBUG) {
                val ms = (System.nanoTime() - startedNs) / 1_000_000L
                com.olympus.iptv.AppLog.info("Guide", "Episode names ${ms}ms rows=${rows.size}")
            }
            if (!isActive || isDestroyed) return@launch
            withContext(Dispatchers.Main) {
                if (isDestroyed) return@withContext
                val changed = ArrayList<String>()
                for ((channel, display) in dressed) {
                    if (programAdapter.programsFor(channel.id) == display) continue
                    rememberEpg(channel.id, com.olympus.iptv.playlist.EpgUtils.nowNext(display))
                    programAdapter.put(channel.id, display)
                    changed.add(channel.id)
                }
                if (changed.isNotEmpty()) programAdapter.redrawChannels(changed)
            }
        }
    }

internal fun BrowseActivity.fillGuideDescriptions(
        playlistId: String,
        rows: List<Pair<Channel, List<com.olympus.iptv.data.EpgProgram>>>
    ): List<Pair<Channel, List<com.olympus.iptv.data.EpgProgram>>> {
        if (rows.isEmpty()) return rows
        if (rows.none { (_, programs) -> programs.any { it.description.isNullOrBlank() } }) return rows
        val ids = ArrayList<String>(rows.size * 2)
        for ((channel, _) in rows) ids.addAll(epgRepo.guideKeys(channel))
        val nowMs = System.currentTimeMillis()
        val full = runCatching {
            (application as OlympusIptvApp).catalogDb.readEpgForChannels(
                playlistId,
                ids,
                com.olympus.iptv.playlist.EpgPaint.fromMs(nowMs),
                com.olympus.iptv.playlist.EpgPaint.toMs(nowMs)
            )
        }.getOrDefault(emptyMap())
        if (full.isEmpty()) return rows
        return rows.map { (channel, programs) ->
            val richer = epgRepo.guideKeys(channel).firstNotNullOfOrNull { key ->
                full[key]?.takeIf { list -> list.any { !it.description.isNullOrBlank() } }
            } ?: return@map channel to programs
            val now = com.olympus.iptv.playlist.EpgUtils.now()
            val upcoming = richer.filter { it.endMillis > now }.sortedBy { it.startMillis }.take(96)
            channel to upcoming.ifEmpty { programs }
        }
    }

internal fun BrowseActivity.finishEpgRefresh(token: Int) {
        if (token != epgStatusToken) return
        epgStatusToken += 1
        val host = binding.epgRefreshStatus
        epgStatusShow?.let { host.removeCallbacks(it) }
        epgStatusShow = null
        host.visibility = View.GONE
    }

internal fun BrowseActivity.loadGuidePrograms(channels: List<Channel>) {
        val missing = channels.filter { channel ->
            channel.kind == ContentKind.LIVE &&
                programAdapter.programsFor(channel.id).isNullOrEmpty() &&
                channel.id !in guideEpgBusy
        }
        missing.forEach { guideEpgBusy.add(it.id) }
        if (missing.isEmpty()) {
            binding.programList.post {
                lastLabelShiftScroll = programAdapter.scrollX
                applyGuideRowHeight(programAdapter.refreshLabelShift(binding.programList))
            }
            if (previewReady()) maybeShowGuidePip()
            return
        }
        val saved = playlist ?: run {
            missing.forEach { guideEpgBusy.remove(it.id) }
            guideEpgStamp = ""
            return
        }
        val fromMemory = ArrayList<Channel>()
        val rememberedRows = ArrayList<Pair<Channel, List<com.olympus.iptv.data.EpgProgram>>>()
        for (channel in missing) {
            val remembered = epgRepo.rememberedUpcoming(saved, channel) ?: continue
            rememberedRows.add(channel to remembered)
        }
        for ((channel, programs) in com.olympus.iptv.playlist.ShowGuide.dressLocal(saved.id, rememberedRows)) {
            rememberEpg(channel.id, com.olympus.iptv.playlist.EpgUtils.nowNext(programs))
            programAdapter.put(channel.id, programs)
            guideEpgBusy.remove(channel.id)
            fromMemory.add(channel)
        }
        if (fromMemory.isNotEmpty()) programAdapter.redrawChannels(fromMemory.map { it.id })
        val unresolved = missing.filter { it.id !in fromMemory.map { channel -> channel.id }.toSet() }
        if (unresolved.isEmpty()) {
            if (previewReady()) maybeShowGuidePip()
            return
        }
        val focusId = focusedGuideChannel(unresolved)?.id
        guideJob = lifecycleScope.launch {
            val startedNs = System.nanoTime()
            val refreshToken = armEpgRefresh()
            epgRepo.beginUserGuide()
            try {
                withContext(Dispatchers.IO) { epgRepo.refreshVisibleGuideIds(saved.id, unresolved) }
                val ids = ArrayList<String>(unresolved.size * 2)
                for (channel in unresolved) ids.addAll(epgRepo.guideKeys(channel))
                val nowMs = System.currentTimeMillis()
                val cached = withContext(Dispatchers.IO) {
                    (application as OlympusIptvApp).catalogDb.readEpgForChannels(
                        saved.id,
                        ids,
                        com.olympus.iptv.playlist.EpgPaint.fromMs(nowMs),
                        com.olympus.iptv.playlist.EpgPaint.toMs(nowMs),
                        titlesOnly = true
                    )
                }
                if (isDestroyed) return@launch
                val now = com.olympus.iptv.playlist.EpgUtils.now()
                val still = ArrayList<Channel>()
                val ready = ArrayList<Pair<Channel, List<com.olympus.iptv.data.EpgProgram>>>()
                for (channel in unresolved) {
                    val list = epgRepo.guideKeys(channel).firstNotNullOfOrNull { key ->
                        cached[key]?.takeIf { it.isNotEmpty() }
                    }
                    if (list == null) {
                        still.add(channel)
                        continue
                    }
                    val upcoming = list.filter { it.endMillis > now }.sortedBy { it.startMillis }.take(96)
                    if (upcoming.isEmpty()) {
                        still.add(channel)
                        continue
                    }
                    ready.add(channel to upcoming)
                }
                com.olympus.iptv.AppLog.info("Guide", "Guide on device ${ready.size}/${unresolved.size}")
                if (ready.isNotEmpty()) showGuideListings(saved.id, ready)
                if (still.isNotEmpty() && !isDestroyed) {
                    val orderedStill = ArrayList<Channel>(still.size)
                    if (focusId != null) still.filterTo(orderedStill) { it.id == focusId }
                    still.filterTo(orderedStill) { it.id != focusId }
                    val missed = ArrayList<Channel>()
                    for (batch in orderedStill.chunked(80)) {
                        if (isDestroyed) return@launch
                        val fromCloud = withContext(Dispatchers.IO) {
                            runCatching { epgRepo.fillVisible(saved, batch) }.getOrDefault(emptyMap())
                        }
                        if (isDestroyed) return@launch
                        val cloudRows = ArrayList<Pair<Channel, List<com.olympus.iptv.data.EpgProgram>>>()
                        for (channel in batch) {
                            val programs = fromCloud[channel.id].orEmpty()
                            if (programs.isEmpty()) missed.add(channel) else cloudRows.add(channel to programs)
                        }
                        if (cloudRows.isEmpty()) continue
                        showGuideListings(saved.id, cloudRows)
                    }
                    if (missed.isNotEmpty()) {
                        val ordered = ArrayList<Channel>(missed.size)
                        if (focusId != null) missed.filterTo(ordered) { it.id == focusId }
                        missed.filterTo(ordered) { it.id != focusId }
                        for (chunk in ordered.chunked(4)) {
                            if (isDestroyed) return@launch
                            val listed = coroutineScope {
                                chunk.map { channel ->
                                    async(Dispatchers.IO) {
                                        channel to runCatching {
                                            epgRepo.quickProviderListing(saved, channel)
                                        }.getOrDefault(emptyList())
                                    }
                                }.awaitAll()
                            }
                            val found = listed.filter { it.second.isNotEmpty() }
                            if (!isDestroyed && found.isNotEmpty()) {
                                withContext(Dispatchers.IO) {
                                    val db = (application as OlympusIptvApp).catalogDb
                                    for ((channel, programs) in found) {
                                        db.writeEpg(saved.id, channel.id, programs)
                                        channel.epgChannelId?.takeIf { it.isNotBlank() && it != channel.id }?.let {
                                            db.writeEpg(saved.id, it, programs)
                                        }
                                    }
                                }
                                showGuideListings(saved.id, found)
                            }
                        }
                    }
                }
                if (!isDestroyed && previewReady()) {
                    maybeShowGuidePip()
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                com.olympus.iptv.AppLog.error("Guide", "The program guide failed to load", error)
            } finally {
                unresolved.forEach { guideEpgBusy.remove(it.id) }
                epgRepo.endUserGuide()
                finishEpgRefresh(refreshToken)
                if (com.olympus.iptv.BuildConfig.DEBUG) {
                    val ms = (System.nanoTime() - startedNs) / 1_000_000L
                    com.olympus.iptv.AppLog.info("Guide", "Guide screen ${ms}ms rows=${unresolved.size}")
                }
            }
            if (isDestroyed) return@launch
            binding.programList.post {
                lastLabelShiftScroll = programAdapter.scrollX
                applyGuideRowHeight(programAdapter.refreshLabelShift(binding.programList))
            }
        }
    }

internal suspend fun BrowseActivity.fetchGuidePrograms(saved: SavedPlaylist, channels: List<Channel>) {
        if (channels.isEmpty()) return
        channels.chunked(24).forEach { batch ->
            val pulled = epgRepo.pullUpcoming(saved, batch)
            val rows = batch.map { channel -> channel to pulled[channel.id].orEmpty() }
            showGuideListings(saved.id, rows)
            batch.forEach { channel ->
                val id = channel.id
                val slot = currentFocus?.tag as? ProgramGuideAdapter.Slot
                val keep = slot != null && visibleChannels.getOrNull(slot.row)?.id == id
                if (landOnOpened && visibleChannels.getOrNull(0)?.id == id) {
                    openFocusTries = 0
                    scheduleGuideFocusRestore { focusCurrentProgram(0) }
                } else if (keep && binding.programPane.visibility == View.VISIBLE) {
                    val column = if (slot.column == 0) currentProgramColumn(slot.row) else slot.column
                    val row = slot.row
                    scheduleGuideFocusRestore {
                        val held = currentFocus?.tag as? ProgramGuideAdapter.Slot
                        if (held != null && held.row == row && held.column == column && currentFocus?.hasFocus() == true) {
                            return@scheduleGuideFocusRestore
                        }
                        focusProgram(row, column)
                    }
                }
            }
            withContext(Dispatchers.Default) { programAdapter.warmCells(batch) }
            if (isDestroyed) return
            programAdapter.redrawChannels(batch.map { it.id })
        }
    }

internal fun BrowseActivity.scheduleGuideAlign(
        source: androidx.recyclerview.widget.RecyclerView,
        target: androidx.recyclerview.widget.RecyclerView
    ) {
        if (guideScrollSync || binding.programPane.visibility != View.VISIBLE) return
        alignGuideSource = source
        alignGuideTarget = target
        source.removeCallbacks(alignGuideRunnable)
        source.postOnAnimation(alignGuideRunnable)
    }

internal fun BrowseActivity.lockGuideRows(force: Boolean = false) {
        if (!viewReady() || !guideReady()) return
        if (section != GuideSection.TV || binding.programPane.visibility != View.VISIBLE) {
            guideAlignRetry = 0
            return
        }
        if (force) guideScrollSync = false
        if (guideScrollSync) return
        alignGuide(binding.channelList, binding.programList)
    }

internal fun BrowseActivity.scrollGuideTogether(row: Int, offset: Int = 0) {
        if (row < 0) return
        val channels = binding.channelList.layoutManager as? LinearLayoutManager
        val programs = binding.programList.layoutManager as? LinearLayoutManager
        guideScrollSync = true
        guideAlignRetry = 0
        if (channels != null) channels.scrollToPositionWithOffset(row, offset) else binding.channelList.scrollToPosition(row)
        if (section == GuideSection.TV && binding.programPane.visibility == View.VISIBLE && programs != null) {
            programs.scrollToPositionWithOffset(row, offset)
        }
        binding.channelList.post {
            if (isDestroyed) {
                guideScrollSync = false
                return@post
            }
            guideScrollSync = false
            if (epgReady()) epgCtl.syncChannelOffset() else lockGuideRows(force = true)
        }
    }

internal fun BrowseActivity.scheduleGuideRealign() {
        if (binding.programPane.visibility != View.VISIBLE) return
        val idle = androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE
        if (binding.channelList.scrollState != idle || binding.programList.scrollState != idle) return
        if (guideRealignPosted) return
        guideRealignPosted = true
        binding.channelList.post {
            guideRealignPosted = false
            if (binding.programPane.visibility != View.VISIBLE) return@post
            if (binding.channelList.scrollState != idle || binding.programList.scrollState != idle) return@post
            lockGuideRows(force = true)
        }
    }

internal fun BrowseActivity.scheduleGuideLock() {
        if (!epgReady() || binding.programPane.visibility != View.VISIBLE) return
        val idle = androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE
        if (binding.channelList.scrollState != idle || binding.programList.scrollState != idle) return
        if (guideLockPosted) return
        guideLockPosted = true
        binding.channelList.post {
            guideLockPosted = false
            if (!epgReady() || binding.programPane.visibility != View.VISIBLE) return@post
            if (binding.channelList.scrollState != idle || binding.programList.scrollState != idle) return@post
            epgCtl.syncChannelOffset()
        }
    }

internal fun BrowseActivity.paintProgramSynopsis(channel: Channel, program: EpgProgram?) {
        if (!viewReady() || !epgReady()) return
        epgCtl.paintSynopsis(channel, program)
    }

internal fun BrowseActivity.rememberGuideUi() {
        if (!viewReady() || !epgReady()) return
        epgCtl.captureScrolls(
            model = browseModel,
            playlistId = playlist?.id,
            sectionKey = when (section) {
                GuideSection.MOVIES -> "vod"
                GuideSection.SHOWS -> "series"
                else -> "live"
            },
            categoryId = selectedCategoryId,
            categoryName = selectedCategoryName,
            menu = guideMenu.name.lowercase(Locale.US)
        )
    }

internal fun BrowseActivity.restoreGuideUiIfPossible() {
        if (!epgReady()) return
        epgCtl.restoreScrolls(browseModel, playlist?.id)
    }

internal fun BrowseActivity.syncGuideScrollStep(
        source: androidx.recyclerview.widget.RecyclerView,
        target: androidx.recyclerview.widget.RecyclerView,
        dy: Int
    ) {
        if (binding.programPane.visibility != View.VISIBLE || guideScrollSync) return
        if (channelAdapter.guideRowHeight > 0 && programAdapter.rowHeight == channelAdapter.guideRowHeight) {
            guideScrollSync = true
            target.scrollBy(0, dy)
            guideScrollSync = false
            if (source.computeVerticalScrollOffset() == target.computeVerticalScrollOffset()) {
                return
            }
        }
        alignGuide(source, target)
    }

internal fun BrowseActivity.alignGuide(
        source: androidx.recyclerview.widget.RecyclerView,
        target: androidx.recyclerview.widget.RecyclerView
    ) {
        if (binding.programPane.visibility != View.VISIBLE) {
            guideAlignRetry = 0
            return
        }
        if (guideScrollSync) return
        val from = source.layoutManager as? LinearLayoutManager ?: return
        val to = target.layoutManager as? LinearLayoutManager ?: return
        if (from.itemCount == 0 || to.itemCount == 0) return
        val index = from.findFirstVisibleItemPosition()
        if (index == androidx.recyclerview.widget.RecyclerView.NO_POSITION) return
        val child = from.findViewByPosition(index)
        val offset = if (child != null) {
            child.top - source.paddingTop
        } else {
            0
        }
        val shown = to.findViewByPosition(index)
        if (child != null && shown != null && (shown.top - target.paddingTop) == offset) {
            lastAlignIndex = index
            lastAlignTop = offset
            guideAlignRetry = 0
            return
        }
        guideScrollSync = true
        lastAlignIndex = index
        lastAlignTop = offset
        to.scrollToPositionWithOffset(index, offset)
        target.post {
            if (isDestroyed || binding.programPane.visibility != View.VISIBLE) {
                guideScrollSync = false
                guideAlignRetry = 0
                return@post
            }
            val followIndex = from.findFirstVisibleItemPosition()
            val followChild = if (followIndex == androidx.recyclerview.widget.RecyclerView.NO_POSITION) {
                null
            } else {
                from.findViewByPosition(followIndex)
            }
            val followShown = if (followIndex == androidx.recyclerview.widget.RecyclerView.NO_POSITION) {
                null
            } else {
                to.findViewByPosition(followIndex)
            }
            if (followChild != null && followShown != null) {
                val want = followChild.top - source.paddingTop
                val got = followShown.top - target.paddingTop
                val delta = got - want
                if (kotlin.math.abs(delta) > 1) {
                    val before = target.computeVerticalScrollOffset()
                    target.scrollBy(0, delta)
                    val leftover = delta - (target.computeVerticalScrollOffset() - before)
                    if (kotlin.math.abs(leftover) > 1) source.scrollBy(0, -leftover)
                }
                lastAlignIndex = followIndex
                lastAlignTop = followChild.top - source.paddingTop
                guideAlignRetry = 0
                guideScrollSync = false
                return@post
            }
            guideScrollSync = false
            if (guideAlignRetry < 6) {
                guideAlignRetry += 1
                target.post { lockGuideRows(force = true) }
            } else {
                guideAlignRetry = 0
            }
        }
    }

internal fun BrowseActivity.currentProgramColumn(row: Int): Int {
        val channel = visibleChannels.getOrNull(row) ?: return 0
        return programAdapter.columnAt(channel, com.olympus.iptv.playlist.EpgUtils.now())
    }

internal fun BrowseActivity.categoryPreviewLogos(category: Category): List<String> {
        val map = when (section) {
            GuideSection.TV -> liveByCategory
            GuideSection.MOVIES -> vodByCategory
            GuideSection.SHOWS -> if (seriesByCategory.isNotEmpty()) seriesByCategory else vodByCategory
        }
        val rows = map[category.id].orEmpty()
        if (rows.isEmpty()) return emptyList()
        val urls = ArrayList<String>(3)
        for (channel in rows) {
            val url = channel.logoUrl?.takeIf { it.isNotBlank() } ?: continue
            if (urls.contains(url)) continue
            urls.add(url)
            if (urls.size >= 3) break
        }
        return urls
    }

internal fun BrowseActivity.invalidateTopWatchedCache() {
        topWatchedIdsBySection = emptyMap()
        topWatchedCacheKey = ""
    }

internal fun BrowseActivity.ensureTopWatchedCache() {
        val key = "${recentStamp}|${favoriteOrder.joinToString()}"
        if (key == topWatchedCacheKey && topWatchedIdsBySection.isNotEmpty()) return
        val countsBySection = HashMap<String, LinkedHashMap<String, Int>>()
        for (entry in recentEntries) {
            val id = entry.channelId?.takeIf { it.isNotBlank() } ?: continue
            val section = entrySection(entry)
            val counts = countsBySection.getOrPut(section) { LinkedHashMap() }
            counts[id] = (counts[id] ?: 0) + 1
        }
        val favIds = favoriteIds.map { it.substringAfter(':') }.toSet()
        val built = HashMap<String, List<String>>(3)
        for ((section, counts) in countsBySection) {
            built[section] = counts.entries
                .filter { it.key in favIds }
                .sortedByDescending { it.value }
                .map { it.key }
                .take(10)
        }
        topWatchedIdsBySection = built
        topWatchedCacheKey = key
    }

internal fun BrowseActivity.idIndex(sectionNow: GuideSection): Map<String, Channel> {
        val indexed = when (sectionNow) {
            GuideSection.TV -> liveById
            GuideSection.MOVIES -> vodById
            GuideSection.SHOWS -> if (seriesById.isNotEmpty()) seriesById else vodById
        }
        if (indexed.isNotEmpty()) return indexed
        return visibleChannels.associateBy { it.id }
    }

internal fun BrowseActivity.indexedPool(data: LoadedPlaylist, sectionNow: GuideSection, categoryId: String?): List<Channel>? {
        if (categoryId == null ||
            categoryId == PlaylistLoader.ALL_ID ||
            categoryId == PlaylistLoader.FAVORITES_ID
        ) {
            return null
        }
        val map = when (sectionNow) {
            GuideSection.TV -> liveByCategory
            GuideSection.MOVIES -> vodByCategory
            GuideSection.SHOWS -> when {
                seriesByCategory.isNotEmpty() -> seriesByCategory
                data.seriesChannels.isNullOrEmpty() -> vodByCategory
                else -> return null
            }
        }
        if (map.isEmpty()) return null
        return map[categoryId].orEmpty()
    }

internal fun BrowseActivity.focusedGuideChannel(channels: List<Channel>): Channel? {
        val slot = currentFocus?.tag as? ProgramGuideAdapter.Slot
        val fromGuide = slot?.let { visibleChannels.getOrNull(it.row) }
        if (fromGuide != null && channels.any { it.id == fromGuide.id }) return fromGuide
        val child = binding.channelList.focusedChild
        val pos = if (child != null) binding.channelList.getChildAdapterPosition(child) else -1
        val fromList = if (pos >= 0) visibleChannels.getOrNull(pos) else null
        if (fromList != null && channels.any { it.id == fromList.id }) return fromList
        return channels.firstOrNull()
    }

internal fun BrowseActivity.onScreenChannels(): List<Channel> {
        val layout = binding.channelList.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager
        val first = layout?.findFirstVisibleItemPosition() ?: -1
        val last = layout?.findLastVisibleItemPosition() ?: -1
        val phoneLive = touchPrimary && com.olympus.iptv.ui.DeviceForm.isCompact(this)
        val ahead = GuideLookahead.aheadCount(touchPrimary, phoneLive)
        if (first < 0 || last < first || visibleChannels.isEmpty()) return visibleChannels.take(ahead)
        val end = GuideLookahead.endIndex(last, visibleChannels.size, ahead)
        return visibleChannels.subList(first.coerceAtMost(end), end + 1).toList()
    }

internal fun BrowseActivity.prefetchEpg(channels: List<Channel>) {
        val saved = playlist ?: return
        val phoneLive = touchPrimary &&
            com.olympus.iptv.ui.DeviceForm.isCompact(this) &&
            section == GuideSection.TV
        if (phoneLive) {
            prefetchPhoneEpg(saved, channels)
            return
        }
        epgPrefetchJob?.cancel()
        val window = onScreenChannels().ifEmpty { channels.take(GuideLookahead.prefetchCount(touchPrimary)) }
        val pending = window.filter {
            it.kind == ContentKind.LIVE &&
                it.id !in guideEpgBusy &&
                programAdapter.programsFor(it.id) == null &&
                !hasReadyEpg(it.id)
        }.take(GuideLookahead.prefetchCount(touchPrimary))
        if (pending.isEmpty()) return
        epgPrefetchJob = lifecycleScope.launch {
            val loaded = coroutineScope {
                pending.map { channel ->
                    async(Dispatchers.IO) {
                        channel.id to runCatching { epgRepo.nowNext(saved, channel) }.getOrDefault(EpgNowNext())
                    }
                }.awaitAll()
            }
            if (!isActive) return@launch
            loaded.forEach { (id, nowNext) ->
                rememberEpg(id, nowNext)
                channelAdapter.notifyEpgChanged(id)
            }
        }
    }

private fun BrowseActivity.phoneEpgWindow(channels: List<Channel>): List<Channel> {
        val layout = binding.channelList.layoutManager as? LinearLayoutManager
        val first = layout?.findFirstVisibleItemPosition() ?: -1
        val last = layout?.findLastVisibleItemPosition() ?: -1
        if (first < 0 || last < first || visibleChannels.isEmpty()) {
            return channels.take(GuideLookahead.ON_SCREEN_AHEAD_PHONE)
        }
        val end = GuideLookahead.endIndex(last, visibleChannels.size, GuideLookahead.ON_SCREEN_AHEAD_PHONE)
        return visibleChannels.subList(first.coerceAtMost(end), end + 1).toList()
    }

private fun BrowseActivity.prefetchPhoneEpg(saved: SavedPlaylist, channels: List<Channel>) {
        val window = if (channels.size <= GuideLookahead.PREFETCH_PHONE) channels else phoneEpgWindow(channels)
        val pending = window.filter {
            it.kind == ContentKind.LIVE && it.seriesId.isNullOrBlank() && !hasReadyEpg(it.id)
        }
        if (pending.isEmpty()) {
            preloadGuideAhead()
            return
        }
        val generation = channelQuery
        val running = epgPrefetchJob
        if (running?.isActive == true) {
            phoneEpgAgain = true
            return
        }
        phoneEpgAgain = false
        epgPrefetchJob = lifecycleScope.launch {
            val savedRows = withContext(Dispatchers.IO) { readSavedEpg(saved.id, pending) }
            if (!isActive || generation != channelQuery) return@launch
            if (savedRows.isNotEmpty()) {
                paintSavedEpg(savedRows)
                for ((id, _) in savedRows) channelAdapter.notifyEpgChanged(id)
            }
            val still = pending.filter { !hasReadyEpg(it.id) }
            if (still.isEmpty() || !isActive || generation != channelQuery) {
                if (generation == channelQuery) preloadGuideAhead()
                return@launch
            }
            if ((application as OlympusIptvApp).playbackHoldsDevice() &&
                (application as OlympusIptvApp).fullScreenOwnsPlayback
            ) {
                return@launch
            }
            val batch = still.take(GuideLookahead.PREFETCH_PHONE)
            val pulled = withContext(Dispatchers.IO) { epgRepo.fillVisible(saved, batch) }
            if (!isActive || generation != channelQuery) return@launch
            for (channel in batch) {
                val programs = pulled[channel.id].orEmpty()
                if (programs.isEmpty()) continue
                rememberEpg(channel.id, com.olympus.iptv.playlist.EpgUtils.nowNext(programs))
                channelAdapter.notifyEpgChanged(channel.id)
            }
            val progressed = savedRows.isNotEmpty() || pulled.values.any { it.isNotEmpty() }
            val leftoverWindow = if (visibleChannels.size <= GuideLookahead.PREFETCH_PHONE) {
                visibleChannels
            } else {
                phoneEpgWindow(visibleChannels)
            }
            val leftover = leftoverWindow.any {
                it.kind == ContentKind.LIVE && it.seriesId.isNullOrBlank() && !hasReadyEpg(it.id)
            }
            if (((leftover && progressed) || phoneEpgAgain) && generation == channelQuery) {
                phoneEpgAgain = false
                prefetchPhoneEpg(saved, visibleChannels)
            } else if (generation == channelQuery) {
                preloadGuideAhead()
            }
        }
    }

internal fun BrowseActivity.setupPipSwipeOpen() {
        if (!touchPrimary) return
        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                if (!pipGestures) return false
                val start = e1 ?: return false
                val dy = start.y - e2.y
                if (dy < 120f || kotlin.math.abs(velocityY) < 800f) return false
                if (kotlin.math.abs(velocityY) < kotlin.math.abs(velocityX)) return false
                val channel = focusedChannel ?: visibleChannels.firstOrNull() ?: return false
                Haptics.tick(binding.channelList)
                play(channel, enterPip = true)
                return true
            }
        })
        binding.channelList.addOnItemTouchListener(object :
            androidx.recyclerview.widget.RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(
                rv: androidx.recyclerview.widget.RecyclerView,
                e: MotionEvent
            ): Boolean {
                detector.onTouchEvent(e)
                return false
            }
        })
    }

internal fun BrowseActivity.toggleGuideFavorite(channel: Channel) {
        val saved = playlist ?: return
        Haptics.confirm(binding.root)
        val section = favoriteSection(section)
        val key = Favorites.keyFor(channel, section)
        val adding = !Favorites.matches(channel, favoriteIds)
        if (adding) {
            favoriteIds.add(key)
            if (!favoriteOrder.contains(key)) favoriteOrder.add(key)
        } else {
            favoriteIds.remove(key)
            favoriteOrder.remove(key)
            if (section == Favorites.LIVE) {
                favoriteIds.remove(channel.id)
                favoriteOrder.remove(channel.id)
            }
        }
        invalidateTopWatchedCache()
        if (!adding && selectedCategoryId == PlaylistLoader.FAVORITES_ID) {
            visibleChannels.removeAll { it.id == channel.id }
            channelAdapter.remove(channel.id)
            if (visibleChannels.isEmpty()) finishChannelPane(emptyList())
        } else {
            channelAdapter.notifyFavoriteChanged(channel.id)
        }
        val app = application as OlympusIptvApp
        app.appScope.launch {
            val base = app.playlistStore.favoritesRevision(saved.id)
            app.playlistStore.setFavorite(saved.id, key, adding)
            if (!adding && section == Favorites.LIVE) {
                app.playlistStore.setFavorite(saved.id, channel.id, false)
            }
            pushFavorites(app, saved.id, base)
            app.appScope.launch { com.olympus.iptv.ui.player.TvLauncherBridge.refreshFavorites(app, saved.id) }
        }
        com.olympus.iptv.ui.ActionPill.show(
            this,
            getString(if (adding) R.string.pill_favorite_add else R.string.pill_favorite_remove, channel.name)
        ) {
            toggleGuideFavorite(channel)
        }
    }

internal fun BrowseActivity.tuneFromLauncher(playlistId: String) {
        val id = intent.getStringExtra(BrowseActivity.EXTRA_TUNE_ID)?.takeIf { it.isNotBlank() } ?: return
        intent.removeExtra(BrowseActivity.EXTRA_TUNE_ID)
        val app = application as OlympusIptvApp
        app.autoResumeUsed = true
        lifecycleScope.launch {
            val channel = withContext(Dispatchers.IO) {
                app.catalogDb.readChannelAny(playlistId, id)
            } ?: return@launch
            if (!isDestroyed && channel.streamUrl.isNotBlank()) play(channel)
        }
    }

internal fun BrowseActivity.paintAutoResume() {
        if (panes.deviceOrNull?.deviceAutoResumeTitle == null) return
        val app = application as OlympusIptvApp
        lifecycleScope.launch {
            val on = withContext(Dispatchers.IO) { app.playlistStore.autoResume() }
            if (isDestroyed) return@launch
            panes.deviceOrNull?.deviceAutoResumeTitle?.text =
                getString(R.string.auto_resume_title) + if (on) " · On" else " · Off"
        }
    }

internal fun BrowseActivity.toggleAutoResume() {
        val app = application as OlympusIptvApp
        lifecycleScope.launch {
            val next = withContext(Dispatchers.IO) { !app.playlistStore.autoResume() }
            withContext(Dispatchers.IO) { app.playlistStore.saveAutoResume(next) }
            if (!isDestroyed) paintAutoResume()
        }
    }

internal fun BrowseActivity.maybeAutoResume(playlistId: String) {
        val app = application as OlympusIptvApp
        if (app.credentialsInvalid(playlistId)) return
        if (app.autoResumeUsed) return
        if (intent.getBooleanExtra(BrowseActivity.EXTRA_SKIP_RESUME, false)) {
            app.autoResumeUsed = true
            return
        }
        app.autoResumeUsed = true
        lifecycleScope.launch {
            val enabled = withContext(Dispatchers.IO) { app.playlistStore.autoResume() }
            if (!enabled || isDestroyed) return@launch
            val id = withContext(Dispatchers.IO) { app.playlistStore.lastChannelId(playlistId) } ?: return@launch
            val channel = withContext(Dispatchers.IO) {
                app.catalogDb.readChannel(playlistId, CatalogDb.LIVE, id)
            } ?: return@launch
            if (isDestroyed || channel.streamUrl.isBlank()) return@launch
            play(channel)
        }
    }

internal fun BrowseActivity.hideGuideChannel(channel: Channel) {
        val saved = playlist ?: return
        val previous = activeConfig.hiddenChannels.orEmpty()
        if (channel.id in previous) return
        activeConfig = activeConfig.copy(hiddenChannels = previous + channel.id)
        visibleChannels.removeAll { it.id == channel.id }
        channelAdapter.remove(channel.id)
        val app = application as OlympusIptvApp
        app.appScope.launch { app.playlistStore.saveLineup(saved.id, activeConfig) }
        com.olympus.iptv.ui.ActionPill.show(this, getString(R.string.pill_hidden, channel.name)) {
            activeConfig = activeConfig.copy(hiddenChannels = previous)
            app.appScope.launch { app.playlistStore.saveLineup(saved.id, activeConfig) }
            render(restoreFocus = true)
        }
    }

internal fun BrowseActivity.maybeShowGuidePip() {
        val app = application as OlympusIptvApp
        val channel = app.lastPlayed?.takeIf {
            it.kind == ContentKind.LIVE && it.seriesId.isNullOrBlank() && it.streamUrl.isNotBlank()
        } ?: return
        if (app.lastPlayedPlaylistId != playlist?.id) return
        if (previewWaitingOnGuide(channel)) return
        previewCtl.showGuidePip(channel) { play(it) }
        if (epgReady()) binding.guideRow.post { epgCtl.syncChannelOffset() }
        paintNowPlayingBar()
    }

internal fun BrowseActivity.playFromGuide(channel: Channel, program: EpgProgram?) {
        val now = System.currentTimeMillis()
        if (program != null && program.endMillis <= now && channel.supportsCatchup()) {
            playCatchup(channel, program)
            return
        }
        if (section == GuideSection.TV &&
            channel.kind == ContentKind.LIVE &&
            previewCtl.previewOnClick(channel)
        ) {
            return
        }
        play(channel)
    }

internal fun AppCompatActivity.finishNoAnim() {
    finish()
    if (android.os.Build.VERSION.SDK_INT >= 34) {
        overrideActivityTransition(android.app.Activity.OVERRIDE_TRANSITION_CLOSE, 0, 0)
    } else {
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
