package com.olympus.iptv.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.olympus.iptv.R
import com.olympus.iptv.ui.browse.BrowseActivity

class StreamTunnelService : Service() {
    private var tunnel: StreamTunnel? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == AppTunnel.STOP) {
            VpnStore.setConnected(this, false)
            AppTunnel.publish(TunnelState.Off)
            shutdown()
            return START_NOT_STICKY
        }
        val saved = VpnStore.load(this)
        val config = saved?.toConfig()
        if (config == null) {
            VpnStore.setConnected(this, false)
            shutdown()
            return START_NOT_STICKY
        }
        startInForeground(getString(R.string.vpn_connecting))
        if (tunnel?.ready() == true) {
            AppTunnel.attachStream(this)
            AppTunnel.publish(TunnelState.On(config.label))
            show(getString(R.string.vpn_stream_connected, config.label))
            return START_STICKY
        }
        tunnel?.stop()
        AppTunnel.attachStream(this)
        AppTunnel.publish(TunnelState.Connecting(config.label))
        val next = StreamTunnel(
            config,
            saved.toBackupConfig(),
            { label ->
                AppTunnel.publish(TunnelState.On(label))
                show(getString(R.string.vpn_stream_connected, label))
            },
            { message ->
                com.olympus.iptv.AppLog.info("VPN", "Mobile stream tunnel failed: $message")
                VpnStore.setConnected(this, false)
                AppTunnel.publish(TunnelState.Failed(message))
                shutdown()
            }
        )
        tunnel = next
        next.start()
        return START_STICKY
    }

    override fun onDestroy() {
        AppTunnel.detachStream(this)
        tunnel?.stop()
        tunnel = null
        super.onDestroy()
    }

    fun proxyPort(): Int = tunnel?.proxyPort ?: 0

    fun ready(): Boolean = tunnel?.ready() == true

    fun openHttp(url: String, userAgent: String, referer: String?): TunnelHttp? =
        tunnel?.openHttp(url, userAgent, referer)

    private fun shutdown() {
        tunnel?.stop()
        tunnel = null
        AppTunnel.detachStream(this)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startInForeground(text: String) {
        val notification = notification(text)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTICE, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTICE, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTICE, notification)
        }
    }

    private fun show(text: String) {
        getSystemService(NotificationManager::class.java)?.notify(NOTICE, notification(text))
    }

    private var channelCreated = false

    private fun notification(text: String): Notification {
        if (!channelCreated && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            if (manager != null && manager.getNotificationChannel(CHANNEL) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL, getString(R.string.vpn_card), NotificationManager.IMPORTANCE_LOW)
                )
            }
            channelCreated = true
        }
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, BrowseActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, StreamTunnelService::class.java).setAction(AppTunnel.STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_vpn)
            .setContentTitle(getString(R.string.vpn_card))
            .setContentText(text)
            .setContentIntent(open)
            .addAction(0, getString(R.string.vpn_disconnect), stop)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "olympus-iptv-stream-vpn"
        private const val NOTICE = 48
    }
}
