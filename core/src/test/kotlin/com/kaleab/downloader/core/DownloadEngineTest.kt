package com.kaleab.downloader.core

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DownloadEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val server = TestServer()
    private val engine = DownloadEngine(RetryPolicy(maxConsecutiveRetries = 3, baseDelayMs = 5))
    private val target by lazy { File(temp.root, "file.bin") }

    @After fun tearDown() = server.close()

    private fun partial(bytes: Int, validator: String = "\"v1\"") {
        DownloadEngine.partFile(target).writeBytes(server.body.copyOf(bytes))
        DownloadEngine.metaFile(target).writeText(validator)
    }

    @Test fun downloadsWholeFile() {
        val result = engine.download(server.url(), target)
        assertEquals(Outcome.COMPLETED, result.outcome)
        assertEquals(server.body.size.toLong(), result.bytesTransferred)
        assertArrayEquals(server.body, target.readBytes())
        assertFalse(DownloadEngine.partFile(target).exists())
    }

    @Test fun resumesFromPartialFile() {
        partial(400_000)
        val result = engine.download(server.url(), target)
        assertEquals(600_000L, result.bytesTransferred)
        assertEquals(400_000L, result.resumedFrom)
        assertEquals("bytes=400000-", server.ranges.single())
        assertArrayEquals(server.body, target.readBytes())
    }

    @Test fun restartsWhenTheServerFileChanged() {
        partial(400_000, validator = "\"old\"")
        val result = engine.download(server.url(), target)
        assertEquals(server.body.size.toLong(), result.bytesTransferred)
        assertArrayEquals(server.body, target.readBytes())
    }

    @Test fun finishesAnAlreadyCompletePartialFile() {
        partial(server.body.size)
        val result = engine.download(server.url(), target)
        assertEquals(Outcome.COMPLETED, result.outcome)
        assertEquals(0L, result.bytesTransferred)
        assertArrayEquals(server.body, target.readBytes())
    }

    @Test fun retriesTransientErrors() {
        server.failures.addAll(listOf(503, 429))
        val result = engine.download(server.url(), target)
        assertEquals(Outcome.COMPLETED, result.outcome)
        assertEquals(2, result.retries)
    }

    @Test fun resumesAfterADroppedConnection() {
        server.cutAfter = 300_000
        val result = engine.download(server.url(), target)
        assertEquals(Outcome.COMPLETED, result.outcome)
        assertEquals(1, result.retries)
        assertTrue(server.ranges.last()!!.startsWith("bytes="))
        assertArrayEquals(server.body, target.readBytes())
    }

    @Test fun givesUpAfterTheRetryLimit() {
        server.failures.addAll(List(10) { 500 })
        val result = engine.download(server.url(), target)
        assertEquals(Outcome.FAILED, result.outcome)
        assertEquals(3, result.retries)
        assertTrue(result.failureReason!!.contains("HTTP 500"))
    }

    @Test fun doesNotRetryNotFound() {
        server.failures.add(404)
        val result = engine.download(server.url(), target)
        assertEquals(Outcome.FAILED, result.outcome)
        assertEquals(0, result.retries)
    }

    @Test fun followsRedirects() {
        assertEquals(Outcome.COMPLETED, engine.download(server.url("/redirect"), target).outcome)
    }

    @Test fun stopsWhenCancelledAndKeepsThePartialFile() {
        val signal = CancelSignal()
        val result = engine.download(server.url(), target, signal) { done, _ -> if (done > 0) signal.cancel() }
        assertEquals(Outcome.STOPPED, result.outcome)
        assertTrue(DownloadEngine.partFile(target).length() > 0)
        assertFalse(target.exists())
    }

    @Test fun backoffDoublesUpToTheCap() {
        val policy = RetryPolicy(baseDelayMs = 1_000, maxDelayMs = 5_000)
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 5_000L), (1..4).map(policy::delayFor))
    }
}
