package com.olympus.iptv.ui.browse

import android.view.View
import com.olympus.iptv.R
import com.olympus.iptv.ui.browse.BrowseActivity.GuideMenu
import com.olympus.iptv.ui.browse.BrowseActivity.GuideSection

internal fun BrowseActivity.tickGuideHeader() {
    if (binding.guideDate.visibility != View.VISIBLE) return
    val now = com.olympus.iptv.playlist.EpgUtils.now()
    val half = now / halfHourMs
    if (half == guideHeaderHalfHour) {
        positionNowLine(programAdapter.scrollX)
        return
    }
    styleGuideHeader()
}

internal fun BrowseActivity.styleGuideHeader() {
    val guide = binding.programPane.visibility == View.VISIBLE && section == GuideSection.TV
    if (guide) {
        binding.groupClock.visibility = View.GONE
    }
    val density = resources.displayMetrics.density
    val height = ((if (guide) 44 else 36) * density).toInt()
    val channelHeader = binding.channelHeader.layoutParams
    if (channelHeader.height != height) {
        channelHeader.height = height
        binding.channelHeader.layoutParams = channelHeader
    }
    val programHeader = binding.programHeaderScroll.layoutParams
    if (guide && programHeader.height != height) {
        programHeader.height = height
        binding.programHeaderScroll.layoutParams = programHeader
    }
    binding.guideDate.visibility = if (guide) View.VISIBLE else View.GONE
    binding.guideNow.visibility = if (guide && !railBrowse()) View.VISIBLE else View.GONE
    val hideCategoryTitle = guide || railBrowse()
    binding.contentTitle.visibility = if (hideCategoryTitle) View.GONE else View.VISIBLE
    if (guide) {
        val dateParams = binding.guideDate.layoutParams
        if (dateParams.height != android.view.ViewGroup.LayoutParams.MATCH_PARENT) {
            dateParams.height = android.view.ViewGroup.LayoutParams.MATCH_PARENT
            binding.guideDate.layoutParams = dateParams
        }
        binding.guideDate.gravity = android.view.Gravity.CENTER_VERTICAL
        val now = com.olympus.iptv.playlist.EpgUtils.now()
        guideHeaderHalfHour = now / halfHourMs
        binding.guideDate.text = com.olympus.iptv.playlist.EpgUtils.formatWhen(now)
    } else {
        guideHeaderHalfHour = -1L
    }
    if (!hideCategoryTitle && selectedCategoryName.isNotEmpty()) paintBreadcrumb(selectedCategoryName)
}

internal fun BrowseActivity.alignGroupRail() {
    binding.btnSearch.post {
        if (!viewReady() || isDestroyed) return@post
        val top = binding.btnSearch.top
        if (top <= 0) return@post
        val bottom = (8 * resources.displayMetrics.density).toInt()
        if (binding.groupColumn.paddingTop == top && binding.groupColumn.paddingBottom == bottom) return@post
        binding.groupColumn.setPadding(0, top, 0, bottom)
    }
}

internal fun BrowseActivity.jumpGuideToNow() {
    if (binding.programPane.visibility != View.VISIBLE || section != GuideSection.TV) return
    ensureProgramGuide()
    val now = com.olympus.iptv.playlist.EpgUtils.now()
    val start = GuideMetrics.start(now, halfHourMs)
    val end = GuideMetrics.end(start)
    if (programAdapter.setWindow(start, end)) {
        buildProgramHeader()
    }
    val row = when {
        focusIsIn(binding.programPane) ->
            (currentFocus?.tag as? ProgramGuideAdapter.Slot)?.row ?: focusedChannelRow()
        focusIsIn(binding.channelList) -> focusedChannelRow()
        else -> focusedChannelRow()
    }
    showMenu(GuideMenu.PROGRAMS)
    focusCurrentProgram(row)
}

internal fun BrowseActivity.buildProgramHeader() {
    browseModel.rememberEpgWindow(programAdapter.windowStart, programAdapter.windowEnd)
    epgCtl.buildHeader()
}

internal fun BrowseActivity.scrollProgramGuide(x: Int) {
    if (guideScrollSync) return
    guideScrollSync = true
    programAdapter.scrollX = x
    binding.programHeaderScroll.scrollTo(x, 0)
    positionNowLine(x)
    for (index in 0 until binding.programList.childCount) {
        val row = binding.programList.getChildAt(index) as? ProgramRowView ?: continue
        if (row.scrollX != x) row.scrollTo(x, 0)
    }
    binding.programList.invalidate()
    guideScrollSync = false
}

internal fun BrowseActivity.positionNowLine(scrollX: Int) {
    if (epgReady()) epgCtl.positionNowLine(scrollX)
}
