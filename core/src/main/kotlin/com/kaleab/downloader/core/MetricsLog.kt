package com.kaleab.downloader.core

import java.io.File

data class Metric(
    val timestamp: Long,
    val fileName: String,
    val outcome: String,
    val elapsedMs: Long,
    val bytesTransferred: Long,
    val resumedFrom: Long,
    val retries: Int,
    val concurrency: Int,
    val failureReason: String,
) {
    val bytesPerSecond: Long get() = if (elapsedMs > 0) bytesTransferred * 1000 / elapsedMs else 0
}

/** Append-only CSV with one row per run of a download, for benchmarking. */
class MetricsLog(private val file: File) {
    @Synchronized
    fun append(m: Metric) {
        file.parentFile?.mkdirs()
        if (!file.exists()) file.writeText(HEADER + "\n")
        val row = listOf(
            m.timestamp, clean(m.fileName), m.outcome, m.elapsedMs, m.bytesTransferred,
            m.resumedFrom, m.retries, m.concurrency, clean(m.failureReason),
        ).joinToString(",")
        file.appendText(row + "\n")
    }

    @Synchronized
    fun read(): List<Metric> {
        if (!file.exists()) return emptyList()
        return file.readLines().drop(1).mapNotNull { line ->
            val c = line.split(',')
            runCatching {
                Metric(
                    c[0].toLong(), c[1], c[2], c[3].toLong(), c[4].toLong(),
                    c[5].toLong(), c[6].toInt(), c[7].toInt(), c[8],
                )
            }.getOrNull()
        }
    }

    @Synchronized fun csv(): String = if (file.exists()) file.readText() else HEADER + "\n"

    @Synchronized fun clear() { file.delete() }

    // Keeps one field per column and stops spreadsheet apps treating text as a formula.
    private fun clean(text: String): String {
        val flat = text.replace(Regex("[,\r\n\"]"), " ")
        return if (flat.firstOrNull() in listOf('=', '+', '-', '@')) "'$flat" else flat
    }

    private companion object {
        const val HEADER =
            "timestamp,file,outcome,elapsed_ms,bytes_transferred,resumed_from,retries,concurrency,failure_reason"
    }
}
