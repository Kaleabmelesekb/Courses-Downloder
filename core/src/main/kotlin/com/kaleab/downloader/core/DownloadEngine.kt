package com.kaleab.downloader.core

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

/** Exponential backoff: base, 2x base, 4x base... up to [maxDelayMs]. */
data class RetryPolicy(
    val maxConsecutiveRetries: Int = 5,
    val maxTotalRetries: Int = 30,
    val baseDelayMs: Long = 1_000,
    val maxDelayMs: Long = 30_000,
) {
    fun delayFor(retry: Int): Long =
        (baseDelayMs shl (retry - 1).coerceIn(0, 20)).coerceAtMost(maxDelayMs)
}

enum class Outcome { COMPLETED, FAILED, STOPPED }

data class DownloadResult(
    val outcome: Outcome,
    val elapsedMs: Long,
    /** Bytes received over the network in this run, including any that had to be fetched again. */
    val bytesTransferred: Long,
    val retries: Int,
    /** Size of the partial file when this run began. */
    val resumedFrom: Long,
    val failureReason: String? = null,
)

/** A failure that retrying will not fix. */
private class PermanentFailure(message: String) : IOException(message)

/**
 * Downloads one file, resuming from `target.part` with an HTTP Range request.
 * The ETag or Last-Modified value is stored beside it and sent as If-Range, so a file that
 * changed on the server is downloaded again from the start instead of being spliced together.
 */
class DownloadEngine(
    private val policy: RetryPolicy = RetryPolicy(),
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 30_000,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val log: (String) -> Unit = {},
) {
    private class Run {
        var transferred = 0L
        var retries = 0
    }

    fun download(
        url: String,
        target: File,
        signal: CancelSignal = CancelSignal(),
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
    ): DownloadResult {
        val started = clock()
        val part = partFile(target)
        val resumedFrom = part.length()
        val run = Run()

        fun result(outcome: Outcome, reason: String? = null) = DownloadResult(
            outcome, clock() - started, run.transferred, run.retries, resumedFrom, reason,
        )

        var consecutive = 0
        while (true) {
            if (signal.isCancelled) return result(Outcome.STOPPED)
            val before = part.length()
            try {
                attempt(url, target, signal, run, onProgress)
                return result(Outcome.COMPLETED)
            } catch (e: Exception) {
                if (signal.isCancelled) return result(Outcome.STOPPED)
                val reason = e.message ?: e.javaClass.simpleName
                if (e !is IOException || e is PermanentFailure) return result(Outcome.FAILED, reason)
                // A connection that keeps making real progress gets a fresh retry budget.
                if (part.length() - before >= PROGRESS_RESET_BYTES) consecutive = 0
                consecutive++
                if (consecutive > policy.maxConsecutiveRetries || run.retries >= policy.maxTotalRetries) {
                    return result(Outcome.FAILED, "Gave up after ${run.retries} retries: $reason")
                }
                run.retries++
                val wait = policy.delayFor(consecutive)
                log("Retry ${run.retries} in ${wait}ms for $url: $reason")
                if (signal.await(wait)) return result(Outcome.STOPPED)
            }
        }
    }

    private fun attempt(
        url: String,
        target: File,
        signal: CancelSignal,
        run: Run,
        onProgress: (Long, Long) -> Unit,
    ) {
        val part = partFile(target)
        val meta = metaFile(target)
        target.parentFile?.mkdirs()

        val validator = if (meta.exists()) meta.readText() else ""
        // Without a validator there is no way to know the partial file still matches.
        val offset = if (validator.isEmpty()) 0L else part.length()

        val connection = open(url, offset, validator, signal)
        try {
            val code = connection.responseCode
            val total: Long
            val writeFrom: Long
            when (code) {
                HttpURLConnection.HTTP_OK -> {
                    writeFrom = 0
                    total = connection.contentLengthLong
                }
                HttpURLConnection.HTTP_PARTIAL -> {
                    val range = CONTENT_RANGE.find(connection.getHeaderField("Content-Range") ?: "")
                    val start = range?.groupValues?.get(1)?.toLongOrNull()
                    if (start != offset) {
                        discard(target)
                        throw IOException("Server returned the wrong byte range")
                    }
                    writeFrom = offset
                    total = range.groupValues[3].toLongOrNull() ?: -1L
                }
                416 -> {
                    val size = connection.getHeaderField("Content-Range")?.substringAfter('/')?.toLongOrNull()
                    if (offset > 0 && size == offset) {
                        finish(target)
                        onProgress(offset, offset)
                        return
                    }
                    discard(target)
                    throw IOException("Saved partial file no longer matches the server")
                }
                408, 429, in 500..599 -> throw IOException("HTTP $code")
                else -> throw PermanentFailure("HTTP $code")
            }

            if (writeFrom == 0L) {
                part.delete()
                meta.writeText(validatorOf(connection))
            }

            var position = writeFrom
            connection.inputStream.use { input ->
                local { RandomAccessFile(part, "rw") }.use { output ->
                    local { output.seek(position) }
                    val buffer = ByteArray(BUFFER_BYTES)
                    onProgress(position, total)
                    while (!signal.isCancelled) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        local { output.write(buffer, 0, read) }
                        position += read
                        run.transferred += read
                        onProgress(position, total)
                    }
                }
            }
            if (signal.isCancelled) throw IOException("Stopped")
            if (total >= 0 && position != total) throw IOException("Connection closed at $position of $total bytes")
            finish(target)
        } finally {
            signal.onCancel(null)
            connection.disconnect()
        }
    }

    /** Follows redirects by hand so Range survives them and HTTPS is never downgraded. */
    private fun open(url: String, offset: Long, validator: String, signal: CancelSignal): HttpURLConnection {
        var current = local { URL(url) }
        repeat(MAX_REDIRECTS + 1) {
            if (current.protocol != "http" && current.protocol != "https") {
                throw PermanentFailure("Only http and https links are supported")
            }
            val connection = current.openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            // Compressed responses would make byte offsets meaningless.
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (offset > 0) {
                connection.setRequestProperty("Range", "bytes=$offset-")
                connection.setRequestProperty("If-Range", validator)
            }
            signal.onCancel { connection.disconnect() }
            if (connection.responseCode !in REDIRECT_CODES) return connection
            val location = connection.getHeaderField("Location")
                ?: throw PermanentFailure("Redirect without a location")
            connection.disconnect()
            val next = URL(current, location)
            if (current.protocol == "https" && next.protocol != "https") {
                throw PermanentFailure("Refused redirect from https to ${next.protocol}")
            }
            current = next
        }
        throw PermanentFailure("Too many redirects")
    }

    private fun validatorOf(connection: HttpURLConnection): String {
        val etag = connection.getHeaderField("ETag")
        // If-Range only accepts strong ETags.
        if (etag != null && !etag.startsWith("W/")) return etag
        return connection.getHeaderField("Last-Modified") ?: ""
    }

    /** Disk and URL errors are permanent; only network errors are worth retrying. */
    private fun <T> local(block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        throw PermanentFailure("Local error: ${e.message}")
    }

    private fun finish(target: File) {
        target.delete()
        if (!partFile(target).renameTo(target)) throw PermanentFailure("Could not save ${target.name}")
        metaFile(target).delete()
    }

    companion object {
        private const val BUFFER_BYTES = 64 * 1024
        private const val PROGRESS_RESET_BYTES = 256 * 1024
        private const val MAX_REDIRECTS = 5
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val CONTENT_RANGE = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""")

        fun partFile(target: File) = File(target.path + ".part")
        fun metaFile(target: File) = File(target.path + ".meta")

        fun discard(target: File) {
            partFile(target).delete()
            metaFile(target).delete()
        }
    }
}
