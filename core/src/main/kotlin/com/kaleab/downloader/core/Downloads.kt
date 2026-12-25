package com.kaleab.downloader.core

import java.io.File
import java.net.URI
import java.util.Properties
import java.util.UUID

enum class Status { QUEUED, RUNNING, PAUSED, COMPLETED, FAILED }

data class DownloadItem(
    val id: String,
    val url: String,
    val fileName: String,
    val status: Status = Status.QUEUED,
    val downloaded: Long = 0,
    val total: Long = -1,
    val error: String? = null,
    val addedAt: Long = 0,
)

/** Turns a link into a safe file name; never returns a path. */
fun fileNameFor(url: String): String {
    val path = runCatching { URI(url).path }.getOrNull().orEmpty()
    val cleaned = path.substringAfterLast('/')
        .replace(Regex("""[^\p{L}\p{N}. _-]"""), "_")
        .trimStart('.', ' ')
        .takeLast(80)
    return cleaned.ifBlank { "download.bin" }
}

/** The download list, saved as one small properties file per item. */
class DownloadRepository(private val root: File) {
    private val stateDir = File(root, "state").apply { mkdirs() }
    private val items = LinkedHashMap<String, DownloadItem>()
    private val listeners = mutableListOf<(List<DownloadItem>) -> Unit>()

    init {
        stateDir.listFiles { f -> f.extension == "properties" }.orEmpty()
            .mapNotNull(::read)
            .sortedBy { it.addedAt }
            .forEach {
                // Nothing is running in a fresh process, so interrupted items go back in line.
                items[it.id] = if (it.status == Status.RUNNING) it.copy(status = Status.QUEUED) else it
            }
    }

    @Synchronized fun all(): List<DownloadItem> = items.values.toList()

    @Synchronized fun get(id: String): DownloadItem? = items[id]

    fun fileFor(item: DownloadItem): File = File(File(File(root, "files"), item.id), item.fileName)

    fun add(url: String, now: Long = System.currentTimeMillis()): DownloadItem {
        val item = DownloadItem(UUID.randomUUID().toString(), url, fileNameFor(url), addedAt = now)
        synchronized(this) {
            items[item.id] = item
            write(item)
        }
        notifyListeners()
        return item
    }

    /** Applies [change] atomically. [persist] is false for frequent progress updates. */
    fun update(id: String, persist: Boolean = true, change: (DownloadItem) -> DownloadItem) {
        synchronized(this) {
            val next = change(items[id] ?: return)
            items[id] = next
            if (persist) write(next)
        }
        notifyListeners()
    }

    fun remove(id: String) {
        synchronized(this) {
            items.remove(id) ?: return
            File(stateDir, "$id.properties").delete()
        }
        notifyListeners()
    }

    fun deleteFiles(id: String) {
        File(File(root, "files"), id).deleteRecursively()
    }

    fun addListener(listener: (List<DownloadItem>) -> Unit) {
        synchronized(listeners) { listeners.add(listener) }
        listener(all())
    }

    fun removeListener(listener: (List<DownloadItem>) -> Unit) {
        synchronized(listeners) { listeners.remove(listener) }
    }

    private fun notifyListeners() {
        synchronized(listeners) {
            val snapshot = all()
            listeners.forEach { it(snapshot) }
        }
    }

    private fun write(item: DownloadItem) {
        val p = Properties()
        p["url"] = item.url
        p["fileName"] = item.fileName
        p["status"] = item.status.name
        p["downloaded"] = item.downloaded.toString()
        p["total"] = item.total.toString()
        p["addedAt"] = item.addedAt.toString()
        item.error?.let { p["error"] = it }
        val temp = File(stateDir, "${item.id}.tmp")
        temp.outputStream().use { p.store(it, null) }
        temp.renameTo(File(stateDir, "${item.id}.properties"))
    }

    private fun read(file: File): DownloadItem? = runCatching {
        val p = Properties()
        file.inputStream().use { p.load(it) }
        DownloadItem(
            id = file.nameWithoutExtension,
            url = p.getProperty("url"),
            fileName = p.getProperty("fileName"),
            status = Status.valueOf(p.getProperty("status")),
            downloaded = p.getProperty("downloaded").toLong(),
            total = p.getProperty("total").toLong(),
            error = p.getProperty("error"),
            addedAt = p.getProperty("addedAt").toLong(),
        )
    }.getOrNull()
}
