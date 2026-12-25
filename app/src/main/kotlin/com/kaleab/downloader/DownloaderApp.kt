package com.kaleab.downloader

import android.app.Application
import android.content.Context
import android.util.Log
import com.kaleab.downloader.core.DownloadEngine
import com.kaleab.downloader.core.DownloadRepository
import com.kaleab.downloader.core.MetricsLog
import java.io.File

class DownloaderApp : Application() {
    val repository by lazy { DownloadRepository(File(filesDir, "downloads")) }
    val metrics by lazy { MetricsLog(File(filesDir, "downloads/metrics.csv")) }
    val engine by lazy { DownloadEngine(log = { Log.i("Downloader", it) }) }
    val settings by lazy { Settings(this) }
}

class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var concurrency: Int
        get() = prefs.getInt("concurrency", 2)
        set(value) = prefs.edit().putInt("concurrency", value).apply()
}
