package com.ditchoom.socket.quic.core.sched

import com.ditchoom.socket.quic.QuicSessionId
import kotlinx.coroutines.Runnable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** PROTOTYPE: a step handed to a lane its loop's thread runs, racing the loop's stop, runs exactly once, off the loop: never dropped. */
class DispatcherRaceTests {
    private class Case(
        wake: (Case) -> Unit,
    ) {
        val pool: HandlerPool
        val outbox: HandlerOutbox
        val lane: HandlerLane
        val ran = AtomicInteger()
        val done = CountDownLatch(1)

        init {
            outbox = HandlerOutbox { wake(this) }
            pool = outbox.loopPool(::testContained)
            lane = pool.lane(outbox, QuicSessionId("race"))
        }

        fun dispatch() = lane.dispatch(EmptyCoroutineContext, Runnable { ran.incrementAndGet(); done.countDown() })
    }

    @Test
    fun theLoopStopsExactlyBetweenThePushAndTheLookForARescue() {
        // The wake runs between the push to the any-thread queue and the pool's look at whether it still runs lanes.
        val c = Case { it.outbox.stopped() }
        c.dispatch()
        assertTrue(c.done.await(10, TimeUnit.SECONDS), "the step ran")
        Thread.sleep(50)
        assertEquals(1, c.ran.get(), "exactly once")
    }

    @Test
    fun theLoopStoppedBeforeTheStepWasHanded() {
        val c = Case { }
        c.outbox.stopped()
        c.dispatch()
        assertTrue(c.done.await(10, TimeUnit.SECONDS), "the step ran")
        Thread.sleep(50)
        assertEquals(1, c.ran.get(), "exactly once")
    }

    @Test
    fun theLoopStopsAfterTheStepWasHandedAndBeforeAnyPassRanIt() {
        val c = Case { }
        c.dispatch()
        assertEquals(0, c.ran.get(), "nothing runs the loop's lane until its thread does")
        c.outbox.stopped()
        assertTrue(c.done.await(10, TimeUnit.SECONDS), "the step ran")
        Thread.sleep(50)
        assertEquals(1, c.ran.get(), "exactly once")
    }

    @Test
    fun manyStepsRacingTheStopAllRunOnceEach() {
        repeat(200) {
            val steps = 8
            val c = Case { }
            val ran = AtomicInteger()
            val all = CountDownLatch(steps)
            val start = CountDownLatch(1)
            val threads =
                List(steps) {
                    Thread {
                        start.await()
                        c.lane.dispatch(EmptyCoroutineContext, Runnable { ran.incrementAndGet(); all.countDown() })
                    }.also { it.start() }
                }
            val stopper = Thread { start.await(); c.outbox.stopped() }.also { it.start() }
            start.countDown()
            threads.forEach { it.join() }
            stopper.join()
            assertTrue(all.await(10, TimeUnit.SECONDS), "every step ran (round $it): ${ran.get()} of $steps")
            Thread.sleep(2)
            assertEquals(steps, ran.get(), "each exactly once (round $it)")
        }
    }
}
