package com.olympus.iptv.ui.player

import android.content.Context
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.olympus.iptv.AppLog

object StreamlinkBridge {
    fun start(
        context: Context,
        url: String,
        userAgent: String?,
        referer: String?,
        proxy: String? = null
    ): String {
        ensure(context)
        val local = Python.getInstance()
            .getModule("stream_bridge")
            .callAttr("start", url, userAgent.orEmpty(), referer.orEmpty(), proxy.orEmpty())
            .toString()
        AppLog.info("Player", "Live player Streamlink")
        return local
    }

    fun stop() {
        if (!Python.isStarted()) return
        runCatching {
            Python.getInstance().getModule("stream_bridge").callAttr("stop")
        }
    }

    private fun ensure(context: Context) {
        if (!Python.isStarted()) {
            Python.start(AndroidPlatform(context.applicationContext))
        }
    }
}
