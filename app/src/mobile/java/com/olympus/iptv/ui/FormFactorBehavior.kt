package com.olympus.iptv.ui

import com.olympus.iptv.ui.browse.BrowseActivity

object FormFactorBehavior {
    fun isTvBuild(): Boolean = false

    fun attachFoldDisplayWatcher(activity: BrowseActivity, onWatch: () -> Unit) {
        // Mobile flow. Phone, tablet, and foldable layout only. This work is paused.
        onWatch()
    }
}
