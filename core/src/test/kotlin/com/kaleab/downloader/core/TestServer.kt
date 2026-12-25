package com.kaleab.downloader.core

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Local mock server with Range, If-Range and injectable faults. */
class TestServer : AutoCloseable {
    @Volatile var body = ByteArray(1_000_000) { (it % 251).toByte() }
    @Volatile var etag = "\"v1\""
    /** Status codes returned, in order, before the server behaves. */
    val failures: MutableList<Int> = Collections.synchronizedList(mutableListOf())
    /** When set, the next response is cut off after this many bytes. */
    @Volatile var cutAfter: Int? = null
    @Volatile var delayMs = 0L
    val ranges: MutableList<String?> = Collections.synchronizedList(mutableListOf())
    private val inFlight = AtomicInteger()
    val peak = AtomicInteger()

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val pool = Executors.newCachedThreadPool()

    init {
        server.executor = pool
        server.createContext("/", ::handle)
        server.start()
    }

    fun url(path: String = "/file.bin") = "http://127.0.0.1:${server.address.port}$path"

    private fun handle(x: HttpExchange) {
        val now = inFlight.incrementAndGet()
        peak.accumulateAndGet(now, ::maxOf)
        try {
            val range = x.requestHeaders.getFirst("Range")
            ranges.add(range)
            if (x.requestURI.path == "/redirect") {
                x.responseHeaders.add("Location", "/file.bin")
                x.sendResponseHeaders(302, -1)
                return
            }
            failures.removeFirstOrNull()?.let { x.sendResponseHeaders(it, -1); return }
            Thread.sleep(delayMs)
            x.responseHeaders.add("ETag", etag)
            var start = 0
            var code = 200
            if (range != null && x.requestHeaders.getFirst("If-Range") == etag) {
                start = range.removePrefix("bytes=").removeSuffix("-").toInt()
                if (start >= body.size) {
                    x.responseHeaders.add("Content-Range", "bytes */${body.size}")
                    x.sendResponseHeaders(416, -1)
                    return
                }
                code = 206
                x.responseHeaders.add("Content-Range", "bytes $start-${body.size - 1}/${body.size}")
            }
            x.sendResponseHeaders(code, (body.size - start).toLong())
            val cut = cutAfter
            cutAfter = null
            x.responseBody.write(body, start, cut ?: (body.size - start))
            x.responseBody.flush()
        } catch (_: Exception) {
            // The client hanging up is expected in pause tests.
        } finally {
            inFlight.decrementAndGet()
            x.close()
        }
    }

    private fun <T> MutableList<T>.removeFirstOrNull(): T? = synchronized(this) {
        if (isEmpty()) null else removeAt(0)
    }

    override fun close() {
        server.stop(0)
        pool.shutdownNow()
    }
}
