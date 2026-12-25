package com.kaleab.downloader.core

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

val CONCURRENCY_CHOICES = listOf(1, 2, 4)

/**
 * Runs queued items, at most [concurrency] at a time. The limit is read continuously, so a
 * change applies without restarting; lowering it lets current downloads finish first.
 */
class QueueRunner(
    private val repository: DownloadRepository,
    private val metrics: MetricsLog,
    private val engine: DownloadEngine,
    private val concurrency: () -> Int,
) {
    private val active = HashMap<String, CancelSignal>()
    private val lock = Object()
    @Volatile private var stopped = false

    /** Blocks until nothing is queued or running, or [stop] is called. */
    fun run() {
        val pool = Executors.newCachedThreadPool()
        try {
            synchronized(lock) {
                while (!stopped) {
                    cancelUnwanted()
                    val limit = concurrency().coerceIn(1, 4)
                    val waiting = repository.all().filter { it.status == Status.QUEUED && it.id !in active }
                    waiting.take((limit - active.size).coerceAtLeast(0)).forEach { item ->
                        val signal = CancelSignal()
                        active[item.id] = signal
                        repository.update(item.id) { it.copy(status = Status.RUNNING, error = null) }
                        pool.execute { process(item, signal, limit) }
                    }
                    if (active.isEmpty() && repository.all().none { it.status == Status.QUEUED }) break
                    lock.wait(POLL_MS)
                }
                active.values.forEach { it.cancel() }
            }
        } finally {
            pool.shutdown()
            pool.awaitTermination(1, TimeUnit.MINUTES)
        }
    }

    fun stop() {
        stopped = true
        synchronized(lock) {
            active.values.forEach { it.cancel() }
            lock.notifyAll()
        }
    }

    /** Stops downloads that were paused or removed. */
    private fun cancelUnwanted() {
        active.forEach { (id, signal) ->
            when (repository.get(id)?.status) {
                null, Status.PAUSED -> signal.cancel()
                // Resumed before the pause took effect: it is still downloading.
                Status.QUEUED -> if (!signal.isCancelled) repository.update(id) { it.copy(status = Status.RUNNING) }
                else -> Unit
            }
        }
    }

    private fun process(item: DownloadItem, signal: CancelSignal, limit: Int) {
        var lastReport = 0L
        val result = try {
            engine.download(item.url, repository.fileFor(item), signal) { done, total ->
                val now = System.nanoTime() / 1_000_000
                if (now - lastReport >= PROGRESS_MS || done == total) {
                    lastReport = now
                    repository.update(item.id, persist = false) { it.copy(downloaded = done, total = total) }
                }
            }
        } catch (e: Throwable) {
            DownloadResult(Outcome.FAILED, 0, 0, 0, 0, e.message ?: e.javaClass.simpleName)
        }

        synchronized(lock) {
            val current = repository.get(item.id)
            val outcome = when {
                current == null -> "CANCELLED"
                result.outcome != Outcome.STOPPED -> result.outcome.name
                current.status == Status.PAUSED -> "PAUSED"
                else -> "INTERRUPTED"
            }
            metrics.append(
                Metric(
                    System.currentTimeMillis(), item.fileName, outcome, result.elapsedMs,
                    result.bytesTransferred, result.resumedFrom, result.retries, limit,
                    result.failureReason.orEmpty(),
                )
            )
            if (current == null) {
                repository.deleteFiles(item.id)
            } else {
                val file = repository.fileFor(item)
                repository.update(item.id) {
                    when (result.outcome) {
                        Outcome.COMPLETED -> it.copy(
                            status = Status.COMPLETED, downloaded = file.length(), total = file.length(),
                        )
                        Outcome.FAILED -> it.copy(status = Status.FAILED, error = result.failureReason)
                        // Paused stays paused; resumed-while-stopping and interrupted go back in line.
                        Outcome.STOPPED -> if (it.status == Status.PAUSED) it else it.copy(status = Status.QUEUED)
                    }.let { next ->
                        if (result.outcome == Outcome.STOPPED) {
                            next.copy(downloaded = DownloadEngine.partFile(file).length())
                        } else next
                    }
                }
            }
            active.remove(item.id)
            lock.notifyAll()
        }
    }

    private companion object {
        const val POLL_MS = 200L
        const val PROGRESS_MS = 250L
    }
}
