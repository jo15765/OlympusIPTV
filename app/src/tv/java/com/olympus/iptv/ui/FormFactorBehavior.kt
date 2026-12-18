package com.olympus.iptv.ui

import com.olympus.iptv.ui.browse.BrowseActivity

object FormFactorBehavior {
    fun isTvBuild(): Boolean = true

    fun attachFoldDisplayWatcher(activity: BrowseActivity, onWatch: () -> Unit) {
        // The tv APK is the set-top box and Android TV flow. It does not fold.
    }
}
