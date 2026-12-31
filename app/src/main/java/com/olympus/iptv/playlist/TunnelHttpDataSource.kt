package com.olympus.iptv.playlist

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.olympus.iptv.AppLog
import com.olympus.iptv.ui.player.PlaybackTrace
import com.olympus.iptv.vpn.AppTunnel
import com.olympus.iptv.vpn.TunnelHttp
import java.io.IOException

internal class TunnelHttpDataSource(
    private val fallback: DataSource,
    private val userAgent: String,
    private val referer: String?
) : BaseDataSource(true) {
    private var tunnelBody: TunnelHttp? = null
    private var usingFallback = false
    private var opened = false
    private var transferOpen = false
    private var uri: Uri? = null
    private var bytesRemaining = C.LENGTH_UNSET.toLong()

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val url = dataSpec.uri.toString()
        if (!url.startsWith("http://") || AppTunnel.streamProxy() == null) {
            return openFallback(dataSpec)
        }
        var current = url
        var hops = 0
        var response: TunnelHttp? = null
        while (hops < 4) {
            response?.close()
            response = AppTunnel.openStreamHttp(current, userAgent, referer)
                ?: break
            if (response.code in 300..399 && !response.location.isNullOrBlank()) {
                current = resolve(current, response.location!!)
                hops += 1
                continue
            }
            break
        }
        if (response == null || response.code !in 200..299) {
            AppLog.info(
                "Player",
                "Tunnel HTTP fallback code=${response?.code ?: 0} ${PlaybackTrace.streamHint(current)}"
            )
            response?.close()
            return openFallback(dataSpec)
        }
        if (dataSpec.position > 0L) {
            var skip = dataSpec.position
            val scratch = ByteArray(16 * 1024)
            while (skip > 0L) {
                val got = response.read(scratch, 0, skip.coerceAtMost(scratch.size.toLong()).toInt())
                if (got < 0) break
                skip -= got
            }
        }
        AppLog.info("Player", "Tunnel HTTP ${response.code} ${PlaybackTrace.streamHint(current)}")
        tunnelBody = response
        opened = true
        bytesRemaining = C.LENGTH_UNSET.toLong()
        transferStarted(dataSpec)
        transferOpen = true
        return C.LENGTH_UNSET.toLong()
    }

    private fun openFallback(dataSpec: DataSpec): Long {
        usingFallback = true
        opened = true
        val length = fallback.open(dataSpec)
        transferStarted(dataSpec)
        transferOpen = true
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (usingFallback) return fallback.read(buffer, offset, length)
        val body = tunnelBody ?: return C.RESULT_END_OF_INPUT
        val got = try {
            body.read(buffer, offset, length)
        } catch (error: IOException) {
            throw HttpDataSource.HttpDataSourceException(
                error,
                DataSpec(uri ?: Uri.EMPTY),
                HttpDataSource.HttpDataSourceException.TYPE_READ
            )
        }
        if (got < 0) return C.RESULT_END_OF_INPUT
        bytesTransferred(got)
        return got
    }

    override fun getUri(): Uri? = if (usingFallback) fallback.uri else uri

    override fun close() {
        if (!opened) return
        opened = false
        if (usingFallback) {
            usingFallback = false
            fallback.close()
        } else {
            runCatching { tunnelBody?.close() }
            tunnelBody = null
        }
        if (transferOpen) {
            transferOpen = false
            transferEnded()
        }
    }

    class Factory(
        private val fallback: DataSource.Factory,
        private val userAgent: String,
        private val referer: String?
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            TunnelHttpDataSource(fallback.createDataSource(), userAgent, referer)
    }

    companion object {
        private fun resolve(base: String, location: String): String {
            if (location.startsWith("http://") || location.startsWith("https://")) return location
            return runCatching { java.net.URI(base).resolve(location).toString() }.getOrDefault(location)
        }
    }
}
