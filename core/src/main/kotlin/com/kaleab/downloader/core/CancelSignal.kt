package com.kaleab.downloader.core

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Cooperative cancellation that can also break a blocked socket read or a backoff wait. */
class CancelSignal {
    private val latch = CountDownLatch(1)
    private var hook: (() -> Unit)? = null

    val isCancelled: Boolean get() = latch.count == 0L

    fun cancel() {
        val toRun = synchronized(this) {
            latch.countDown()
            hook.also { hook = null }
        }
        toRun?.let { runCatching(it) }
    }

    /** Sets the action that aborts the current blocking call. Runs it now if already cancelled. */
    fun onCancel(action: (() -> Unit)?) {
        val runNow = synchronized(this) {
            if (isCancelled) true else { hook = action; false }
        }
        if (runNow) action?.let { runCatching(it) }
    }

    /** Waits up to [millis]; returns true if cancelled. */
    fun await(millis: Long): Boolean = latch.await(millis, TimeUnit.MILLISECONDS)
}
