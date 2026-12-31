package com.olympus.iptv.playlist

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.olympus.iptv.OlympusIptvApp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class CatalogSyncWorker : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val app = application as? OlympusIptvApp ?: return false
        app.appScope.launch {
            if (app.catalogPullActive() || app.playbackHoldsDevice()) {
                jobFinished(params, app.playbackHoldsDevice())
                return@launch
            }
            val saved = runCatching { app.playlistStore.session.first() }.getOrNull()
            if (saved != null) {
                val minutes = runCatching { app.playlistStore.refreshIntervalMinutes() }
                    .getOrDefault(com.olympus.iptv.data.PlaylistStore.DEFAULT_REFRESH_MINUTES)
                    .coerceAtLeast(1)
                val due = app.playlistStore.lastRefreshAt(saved.id) + minutes * 60_000L
                if (due <= System.currentTimeMillis()) {
                    runCatching { CatalogIngest.start(app, saved).await() }.let { }
                    if (!MeteredNetwork.limited(app)) app.warmFresh(saved.id)
                }
            }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = true

    companion object {
        private const val JOB_ID = 2706

        fun schedule(context: Context) {
            val app = context.applicationContext as? OlympusIptvApp ?: return
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            val minutes = runCatching {
                runBlocking { app.playlistStore.refreshIntervalMinutes() }
            }.getOrDefault(com.olympus.iptv.data.PlaylistStore.DEFAULT_REFRESH_MINUTES)
            val periodMs = minutes.coerceAtLeast(15) * 60_000L
            val builder = JobInfo.Builder(JOB_ID, ComponentName(context, CatalogSyncWorker::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .setPeriodic(periodMs)
            scheduler.schedule(builder.build())
        }
    }
}
