package com.olympus.iptv

import android.content.ComponentCallbacks2
import android.content.res.Configuration
import coil3.SingletonImageLoader

object MemoryTrim {

    fun trimForPlayback(app: OlympusIptvApp) {
        runCatching { SingletonImageLoader.get(app).memoryCache?.clear() }.let { }
        runCatching { com.olympus.iptv.data.NameStrip.clearCaches() }.let { }
        runCatching { app.catalogDb.releaseMemory() }.let { }
        runCatching { com.olympus.iptv.portal.DashboardHost.clearGuideCache() }.let { }
    }

    fun install(app: OlympusIptvApp) {
        app.registerComponentCallbacks(object : ComponentCallbacks2 {
            override fun onTrimMemory(level: Int) {
                @Suppress("DEPRECATION")
                val lowLevel = ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
                if (level < lowLevel && level != ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
                    return
                }
                runCatching { SingletonImageLoader.get(app).memoryCache?.clear() }.let { }
                runCatching { app.epgRepository.trimForPressure() }.let { }
                runCatching { com.olympus.iptv.ui.BackdropGlow.release() }.let { }
                runCatching { com.olympus.iptv.data.NameStrip.clearCaches() }.let { }
                runCatching { app.catalogDb.releaseMemory() }.let { }
                runCatching { com.olympus.iptv.portal.DashboardHost.clearGuideCache() }.let { }
            }

            override fun onConfigurationChanged(newConfig: Configuration) = Unit

            @Deprecated("Kept for older callback clients")
            override fun onLowMemory() {
                onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
            }
        })
    }
}
