package com.ditchoom.testshared

import kotlinx.coroutines.Dispatchers
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.coroutines.EmptyCoroutineContext

/**
 * `Dispatchers.Default` as kotlinx.coroutines 1.11.0 leaves it in its rare order (#4528): what is dispatched there is not run. Every thread
 * it may use is held until the block returns, so the order is there each time and not once in a million: work of the library that hops
 * there does not come back, and the test says which.
 *
 * The same order can meet `Dispatchers.IO`, whose threads are the same scheduler's: every free one goes to sleep as work comes in, and with nothing
 * else running nothing wakes them. That is not what is asked here, so something is sent to `Dispatchers.IO` now and then, as in any program that
 * does more than this. It runs nothing that waits for `Dispatchers.Default`.
 *
 * They are let go after [LONGEST_SECONDS] at the latest: a test that failed by its own shorter bound still has its connections to end, and the
 * code it found waiting for `Dispatchers.Default` would keep that end waiting for ever.
 */
internal object HeldDefault {
    private const val LONGEST_SECONDS = 30L
    private const val IO_EVERY_MILLIS = 100L

    /** As many threads as the scheduler gives to `Dispatchers.Default`. */
    private val threads: Int =
        Integer.getInteger("kotlinx.coroutines.scheduler.core.pool.size", Runtime.getRuntime().availableProcessors().coerceAtLeast(2))

    fun <T> during(block: () -> T): T {
        val held = CountDownLatch(threads)
        val letGo = CountDownLatch(1)
        repeat(threads) {
            Dispatchers.Default.dispatch(EmptyCoroutineContext) {
                held.countDown()
                letGo.await(LONGEST_SECONDS, TimeUnit.SECONDS)
            }
        }
        try {
            // The scheduler may lose the wake-up of these too: anything else sent there ends that.
            while (!held.await(1, TimeUnit.SECONDS)) Dispatchers.Default.dispatch(EmptyCoroutineContext) { }
            thread(isDaemon = true, name = "held-default-io") {
                while (!letGo.await(IO_EVERY_MILLIS, TimeUnit.MILLISECONDS)) Dispatchers.IO.dispatch(EmptyCoroutineContext) { }
            }
            return block()
        } finally {
            letGo.countDown()
        }
    }
}
