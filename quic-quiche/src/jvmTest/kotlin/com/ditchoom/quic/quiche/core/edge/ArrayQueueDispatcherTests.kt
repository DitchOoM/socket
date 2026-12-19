package com.ditchoom.quic.quiche.core.edge

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The dispatcher a loop resumes readers through must never make the loop wait. */
class ArrayQueueDispatcherTests {
    @Test
    fun aHandOffToAFullDispatcherThrowsAndNeverWaits() {
        val dispatcher = ArrayQueueDispatcher("full-dispatcher-reader")
        val held = CountDownLatch(1)
        val running = CountDownLatch(1)
        val ran = java.util.concurrent.atomic.AtomicInteger()
        try {
            dispatcher.dispatch(EmptyCoroutineContext) {
                running.countDown()
                held.await()
            }
            assertTrue(running.await(10, TimeUnit.SECONDS), "the reader's thread never took its first task")
            val outcome = AtomicReference<Throwable?>()
            val producer =
                Thread {
                    try {
                        repeat(1_000) { dispatcher.dispatch(EmptyCoroutineContext) { ran.incrementAndGet() } }
                    } catch (full: IllegalStateException) {
                        outcome.set(full)
                    }
                }
            producer.start()
            producer.join(10_000)
            assertTrue(!producer.isAlive, "a hand-off to a full dispatcher waited for room")
            assertTrue(outcome.get() is IllegalStateException, "a hand-off to a full dispatcher did not say it was full")
            assertEquals(64, dispatcher.depth, "the ring held the tasks it had room for")
        } finally {
            held.countDown()
            dispatcher.close()
        }
    }

    @Test
    fun tasksFromManyProducersAllRunOnTheReadersThreadInEachProducersOrder() {
        val dispatcher = ArrayQueueDispatcher("ordered-dispatcher-reader")
        val producers = 4
        val each = 5_000
        val done = CountDownLatch(producers * each)
        val last = IntArray(producers) { -1 }
        val outOfOrder = java.util.concurrent.atomic.AtomicInteger()
        val offThread = java.util.concurrent.atomic.AtomicInteger()
        try {
            val threads =
                List(producers) { producer ->
                    Thread {
                        for (n in 0 until each) {
                            // The ring holds 64: a producer that is ahead of the reader waits outside the dispatcher.
                            while (dispatcher.depth >= 32) Thread.onSpinWait()
                            dispatcher.dispatch(EmptyCoroutineContext) {
                                if (Thread.currentThread() !== dispatcher.thread) offThread.incrementAndGet()
                                if (last[producer] != n - 1) outOfOrder.incrementAndGet()
                                last[producer] = n
                                done.countDown()
                            }
                        }
                    }.also { it.start() }
                }
            assertTrue(done.await(60, TimeUnit.SECONDS), "tasks were lost: ${done.count} of ${producers * each} never ran")
            threads.forEach { it.join() }
            assertEquals(0, offThread.get())
            assertEquals(0, outOfOrder.get())
        } finally {
            dispatcher.close()
        }
    }
}
