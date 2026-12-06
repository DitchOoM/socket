package com.ditchoom.http.client

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The pool's permits, each race forced on a test dispatcher: first come first served, a permit given back while
 * callers wait never taken by a later caller's try, a waiter cancelled in the queue leaves it, and one cancelled as a
 * permit reaches it gives the permit back.
 */
@OptIn(ExperimentalCoroutinesApi::class)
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
}
