package com.kaleab.downloader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.kaleab.downloader.core.QueueRunner
import com.kaleab.downloader.core.Status
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One foreground worker drains the whole queue, which keeps the parallel limit exact. */
class QueueWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val app = context.applicationContext as DownloaderApp

    // A stopped worker may still be closing files when its replacement starts.
    override suspend fun doWork(): Result = gate.withLock { drainQueue() }

    private suspend fun drainQueue(): Result = coroutineScope {
        if (app.repository.all().none { it.status == Status.QUEUED }) return@coroutineScope Result.success()

        // Android can refuse a foreground start from the background; the download still runs.
        runCatching { setForeground(getForegroundInfo()) }
            .onFailure { Log.w("Downloader", "Running without a foreground service", it) }

        val runner = QueueRunner(app.repository, app.metrics, app.engine) { app.settings.concurrency }
        val ticker = launch {
            val manager = applicationContext.getSystemService(NotificationManager::class.java)
            while (true) {
                delay(1_000)
                manager.notify(NOTIFICATION_ID, notification())
            }
        }
        val queue = async(Dispatchers.IO) { runner.run() }
        try {
            queue.await()
        } finally {
            // Also reached when WorkManager stops the work, for example when the network drops.
            runner.stop()
            ticker.cancel()
        }
        Result.success()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification())
        }

    private fun notification(): Notification {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW)
        )
        val items = app.repository.all()
        val running = items.filter { it.status == Status.RUNNING }
        val waiting = items.count { it.status == Status.QUEUED }
        val known = running.filter { it.total > 0 }
        val total = known.sumOf { it.total }
        val percent = if (total > 0) (known.sumOf { it.downloaded } * 100 / total).toInt() else 0
        val open = PendingIntent.getActivity(
            applicationContext, 0,
            Intent(applicationContext, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Downloading ${running.size} file(s)")
            .setContentText("$waiting waiting")
            .setProgress(100, percent, total <= 0)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        private val gate = Mutex()
        private const val CHANNEL = "downloads"
        private const val NOTIFICATION_ID = 1

        fun start(context: Context) {
            val request = OneTimeWorkRequestBuilder<QueueWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            // Appending means an item added while the last worker is finishing is not stranded.
            WorkManager.getInstance(context)
                .enqueueUniqueWork("queue", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }
    }
}
