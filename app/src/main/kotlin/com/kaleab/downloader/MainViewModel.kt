package com.kaleab.downloader

import android.app.Application
import android.os.Build
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.kaleab.downloader.core.DownloadItem
import com.kaleab.downloader.core.Metric
import com.kaleab.downloader.core.Status
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as DownloaderApp

    private val _items = MutableStateFlow(emptyList<DownloadItem>())
    val items = _items.asStateFlow()
    private val _metrics = MutableStateFlow(emptyList<Metric>())
    val metrics = _metrics.asStateFlow()
    private val _concurrency = MutableStateFlow(app.settings.concurrency)
    val concurrency = _concurrency.asStateFlow()

    private val listener: (List<DownloadItem>) -> Unit = { _items.value = it }

    init {
        app.repository.addListener(listener)
        if (app.repository.all().any { it.status == Status.QUEUED }) QueueWorker.start(app)
    }

    override fun onCleared() = app.repository.removeListener(listener)

    /** Returns an error message, or null if the link was queued. */
    fun add(link: String): String? {
        val url = link.trim()
        // Android blocks cleartext traffic, so plain http would only fail later.
        if (!url.startsWith("https://", ignoreCase = true)) return "Enter a link that starts with https://"
        app.repository.add(url)
        QueueWorker.start(app)
        return null
    }

    fun pause(item: DownloadItem) =
        app.repository.update(item.id) {
            if (it.status == Status.QUEUED || it.status == Status.RUNNING) it.copy(status = Status.PAUSED) else it
        }

    fun resume(item: DownloadItem) {
        app.repository.update(item.id) { it.copy(status = Status.QUEUED, error = null) }
        QueueWorker.start(app)
    }

    fun remove(item: DownloadItem) {
        app.repository.remove(item.id)
        viewModelScope.launch(Dispatchers.IO) { app.repository.deleteFiles(item.id) }
    }

    fun setConcurrency(value: Int) {
        app.settings.concurrency = value
        _concurrency.value = value
    }

    fun fileFor(item: DownloadItem) = app.repository.fileFor(item)

    fun export(item: DownloadItem) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { exportToDownloads(app, app.repository.fileFor(item)) }
            }
            val message = if (result.isSuccess) "Saved to Downloads" else "Export failed: ${result.exceptionOrNull()?.message}"
            Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
        }
    }

    fun refreshMetrics() {
        viewModelScope.launch { _metrics.value = withContext(Dispatchers.IO) { app.metrics.read().reversed() } }
    }

    fun clearMetrics() {
        app.metrics.clear()
        refreshMetrics()
    }

    fun metricsCsv(): String = app.metrics.csv()
}
