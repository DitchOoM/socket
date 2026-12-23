package com.ditchoom.http.client

import com.ditchoom.io.Deadline
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.OneShot
import com.ditchoom.sansio.testkit.VirtualClock
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The pool's permits, each race forced on a test dispatcher: first come first served, a permit given back while
 * callers wait never taken by a later caller's try, a waiter cancelled in the queue leaves it, and one cancelled as a
 * permit reaches it gives the permit back.
 */
@OptIn(ExperimentalCoroutinesApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class, com.ditchoom.io.InternalIoApi::class)
class PermitsTest {
    @Test
    fun waitersAreServedInArrivalOrderAndATryNeverJumpsTheQueue() =
        runTest {
            val p = Permits(1)
            assertTrue(p.tryAcquire())
            val order = ArrayList<Int>()
            val waiters = (1..3).map { n -> launch(start = CoroutineStart.UNDISPATCHED) { p.acquire().also { order += n } } }
            p.release()
            assertFalse(p.tryAcquire(), "the permit went to the oldest waiter, not to a later try")
            runCurrent()
            assertEquals(listOf(1), order)
            p.release()
            p.release()
            runCurrent()
            assertEquals(listOf(1, 2, 3), order)
            waiters.forEach { it.join() }
            p.release()
            assertEquals(1, p.available())
        }

    @Test
    fun aWaiterCancelledInTheQueueLeavesIt() =
        runTest {
            val p = Permits(1)
            assertTrue(p.tryAcquire())
            val first = launch(start = CoroutineStart.UNDISPATCHED) { p.acquire() }
            var second = 0
            launch(start = CoroutineStart.UNDISPATCHED) {
                p.acquire()
                second = 1
            }
            first.cancel()
            runCurrent()
            p.release()
            runCurrent()
            assertEquals(1, second, "the permit skipped the cancelled waiter")
            p.release()
            assertEquals(1, p.available())
        }

    @Test
    fun aWaiterCancelledAsThePermitReachesItGivesItBack() =
        runTest {
            val p = Permits(1)
            assertTrue(p.tryAcquire())
            var got = 0
            val waiter =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    p.acquire()
                    got = 1
                }
            p.release() // handed to the waiter; its resumption is dispatched, not yet run
            waiter.cancel() // cancelled before it runs: it never sees the permit
            runCurrent()
            assertEquals(0, got)
            assertEquals(1, p.available(), "the handed permit came back")
        }

    /** Runs [cancel] as a bounded wait is over with its answer, before that answer is with who waited. */
    private class EndsWith(
        private val clock: VirtualClock,
        private val cancel: () -> Unit,
    ) : Clock by clock {
        override fun wakeAt(
            time: Nanos,
            on: CoroutineContext,
            wake: LaneWake,
        ): OneShot {
            val timer = clock.wakeAt(time, on, wake)
            return object : OneShot {
                override fun cancel() {
                    timer.cancel()
                    this@EndsWith.cancel()
                }
            }
        }
    }

    @Test
    fun aBoundedWaiterCancelledOnceItHasThePermitGivesItBack() =
        runTest {
            val p = Permits(1)
            assertTrue(p.tryAcquire())
            lateinit var waiter: Job
            var got = 0
            waiter =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    p.acquireWithin(Deadline.Within(1.seconds), EndsWith(VirtualClock()) { waiter.cancel() }).let { }
                    got = 1
                }
            p.release()
            runCurrent()
            assertEquals(0, got, "the caller was cancelled")
            assertEquals(1, p.available(), "the permit came back")
        }

    @Test
    fun aBoundedWaitEndsWithoutAPermitWhenItsTimeIsUp() =
        runTest {
            val p = Permits(1)
            assertTrue(p.tryAcquire())
            val clock = VirtualClock()
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { p.acquireWithin(Deadline.Within(1.seconds), clock) }
            clock.advance(1.seconds.inWholeNanoseconds)
            runCurrent()
            assertFalse(waiter.await())
            p.release()
            assertEquals(1, p.available())
        }
}
