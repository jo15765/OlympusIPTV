package com.olympus.iptv.ui.browse

import com.olympus.iptv.data.Channel
import com.olympus.iptv.data.NameStrip
import com.olympus.iptv.data.PlaylistStore

internal fun BrowseActivity.widestNamePx(): Float {
    val size = android.util.TypedValue.applyDimension(
        android.util.TypedValue.COMPLEX_UNIT_SP,
        13f,
        resources.displayMetrics
    )
    if (!namePaintReady || namePaint.textSize != size) {
        namePaint.textSize = size
        namePaint.typeface = android.graphics.Typeface.DEFAULT
        namePaintReady = true
        fittedList = null
        fittedNameCount = 0
        fittedNameFirstId = null
    }
    val channels = visibleChannels
    val firstId = channels.firstOrNull()?.id
    if (firstId == fittedNameFirstId && channels.size == fittedNameCount && fittedNameCount > 0) {
        return fittedTextPx
    }
    var start = 0
    var widest = 0f
    if (firstId != null && firstId == fittedNameFirstId && fittedNameCount in 1..channels.size) {
        start = fittedNameCount
        widest = fittedTextPx
    }
    for (index in start until channels.size) {
        val measured = namePaint.measureText(NameStrip.shown(channels[index].name))
        if (measured > widest) widest = measured
    }
    fittedNameFirstId = firstId
    fittedNameCount = channels.size
    fittedTextPx = widest
    return widest
}

internal fun BrowseActivity.sameNames(previous: List<Channel>, channels: List<Channel>): Boolean {
    for (index in previous.indices) {
        if (previous[index].name != channels[index].name) return false
    }
    return true
}

internal fun BrowseActivity.baseGuideRowDp(): Int =
    if (touchPrimary) 56 else GuideMetrics.rowDp(guideDensity == PlaylistStore.GUIDE_COMPACT, tall = false)

internal fun BrowseActivity.tallGuideRowDp(): Int =
    if (touchPrimary) 64 else GuideMetrics.rowDp(guideDensity == PlaylistStore.GUIDE_COMPACT, tall = true)

internal fun BrowseActivity.syncProgramRowHeight() {
    applyGuideRowHeight(guideRowsTall)
}

internal fun BrowseActivity.applyGuideRowHeight(tall: Boolean) {
    guideRowsTall = tall
    val dp = if (tall) tallGuideRowDp() else baseGuideRowDp()
    val height = GuideMetrics.rowPx(dp, resources.displayMetrics.density)
    val programChanged = programAdapter.rowHeight != height
    val channelChanged = channelAdapter.guideRowHeight != height
    if (!programChanged && !channelChanged) {
        if (binding.programPane.visibility == android.view.View.VISIBLE) lockGuideRows()
        return
    }
    programAdapter.rowHeight = height
    channelAdapter.guideRowHeight = height
    applyAttachedRowHeight(binding.programList, height)
    if (binding.programPane.visibility == android.view.View.VISIBLE) {
        applyAttachedRowHeight(binding.channelList, height)
        binding.programList.post {
            lockGuideRows(force = true)
        }
    }
}

private fun applyAttachedRowHeight(list: androidx.recyclerview.widget.RecyclerView, height: Int) {
    for (index in 0 until list.childCount) {
        val child = list.getChildAt(index)
        val params = child.layoutParams ?: continue
        if (params.height == height && child.minimumHeight == height) continue
        params.height = height
        child.minimumHeight = height
        child.layoutParams = params
    }
}
