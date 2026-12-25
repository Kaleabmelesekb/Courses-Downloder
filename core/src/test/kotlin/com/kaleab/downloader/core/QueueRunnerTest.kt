package com.kaleab.downloader.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.concurrent.thread

class QueueRunnerTest {
    @get:Rule val temp = TemporaryFolder()
    private val server = TestServer()
    private val repository by lazy { DownloadRepository(temp.root) }
    private val metrics by lazy { MetricsLog(File(temp.root, "metrics.csv")) }
    private val engine = DownloadEngine(RetryPolicy(baseDelayMs = 5))

    @After fun tearDown() = server.close()

    private fun runner(limit: Int) = QueueRunner(repository, metrics, engine) { limit }

    private fun waitUntil(condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!condition()) {
            check(System.currentTimeMillis() < end) { "Timed out" }
            Thread.sleep(10)
        }
    }

    @Test fun respectsTheConcurrencyLimit() {
        for (limit in listOf(1, 2, 4)) {
            server.peak.set(0)
            server.delayMs = 150
            repeat(5) { repository.add(server.url()) }
            runner(limit).run()
            assertEquals("limit $limit", limit, server.peak.get())
        }
        assertEquals(15, repository.all().count { it.status == Status.COMPLETED })
        assertEquals(15, metrics.read().size)
    }

    @Test fun pauseThenResumeCompletes() {
        server.delayMs = 500
        val item = repository.add(server.url())
        val first = runner(1)
        val worker = thread { first.run() }
        waitUntil { server.ranges.isNotEmpty() }
        repository.update(item.id) { it.copy(status = Status.PAUSED) }
        worker.join(5_000)
        assertFalse(worker.isAlive)
        assertEquals(Status.PAUSED, repository.get(item.id)!!.status)
        assertEquals("PAUSED", metrics.read().single().outcome)

        server.delayMs = 0
        repository.update(item.id) { it.copy(status = Status.QUEUED) }
        runner(1).run()
        assertEquals(Status.COMPLETED, repository.get(item.id)!!.status)
    }

    @Test fun cancelRemovesTheItemAndItsFiles() {
        server.delayMs = 500
        val item = repository.add(server.url())
        val queue = runner(1)
        val worker = thread { queue.run() }
        waitUntil { server.ranges.isNotEmpty() }
        repository.remove(item.id)
        worker.join(5_000)
        assertFalse(worker.isAlive)
        assertNull(repository.get(item.id))
        assertFalse(repository.fileFor(item).parentFile!!.exists())
        assertEquals("CANCELLED", metrics.read().single().outcome)
    }

    @Test fun stoppingTheRunnerRequeuesTheItem() {
        server.delayMs = 500
        val item = repository.add(server.url())
        val queue = runner(1)
        val worker = thread { queue.run() }
        waitUntil { server.ranges.isNotEmpty() }
        queue.stop()
        worker.join(5_000)
        assertEquals(Status.QUEUED, repository.get(item.id)!!.status)
    }

    @Test fun recordsFailures() {
        server.failures.add(403)
        val item = repository.add(server.url())
        runner(1).run()
        assertEquals(Status.FAILED, repository.get(item.id)!!.status)
        assertEquals("HTTP 403", metrics.read().single().failureReason)
    }

    @Test fun listSurvivesARestart() {
        val item = repository.add(server.url())
        repository.update(item.id) { it.copy(status = Status.RUNNING) }
        assertEquals(Status.QUEUED, DownloadRepository(temp.root).get(item.id)!!.status)
    }

    @Test fun fileNamesCannotEscapeTheFolder() {
        assertEquals("download.bin", fileNameFor("https://example.org/"))
        assertEquals("download.bin", fileNameFor("https://example.org/.."))
        assertFalse('/' in fileNameFor("https://example.org/a/..%2F..%2Fsecret"))
        assertEquals("My file.pdf", fileNameFor("https://example.org/dir/My%20file.pdf?token=1"))
    }
}
