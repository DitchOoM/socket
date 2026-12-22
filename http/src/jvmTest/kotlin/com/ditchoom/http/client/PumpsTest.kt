package com.ditchoom.http.client

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The pump threads: connections pinned in turn, a lane blocked holds up only the connections pinned to it, no thread
 * before the first task, and none left once idle.
 */
class PumpsTest {
    @Test
    fun `the shared pumps use half the processors, one to two lanes`() {
        assertEquals(
            listOf(1, 1, 2, 2, 2),
            listOf(1, 2, 4, 8, 16).map { Pumps.lanesFor(it) },
        )
    }

    private fun threadsNamed(prefix: String): List<Thread> =
        Thread.getAllStackTraces().keys.filter {
            it.name.startsWith(prefix) &&
                it.isAlive
        }

    private suspend fun threadOf(lane: kotlinx.coroutines.CoroutineDispatcher): Thread = withContext(lane) { Thread.currentThread() }

    @Test
    fun connectionsArePinnedToTheLanesInTurn() =
        runBlocking {
            val pumps = Pumps(2, name = "pumps-turn")
            val a = pumps.pin()
            val b = pumps.pin()
            val c = pumps.pin()
            assertNotEquals(threadOf(a), threadOf(b), "the second connection goes to the second lane")
            assertEquals(threadOf(a), threadOf(c), "the third goes back to the first")
        }

    @Test
    fun aBlockedLaneHoldsUpOnlyTheConnectionsPinnedToIt() =
        runBlocking {
            val pumps = Pumps(2, name = "pumps-blocked")
            val blocked = pumps.pin()
            val other = pumps.pin()
            val alsoBlocked = pumps.pin()
            val release = CountDownLatch(1)
            val entered = CompletableDeferred<Unit>()
            // Who ran where, and in what order: the order is a counter, not a clock.
            val order =
                java.util.concurrent.atomic
                    .AtomicInteger()
            val holderThread =
                java.util.concurrent.atomic
                    .AtomicReference<Thread?>(null)
            val releasedAt =
                java.util.concurrent.atomic
                    .AtomicInteger()
            // A turn that blocks its thread, as a handler that blocks on the connection's thread would.
            val holder =
                launch(blocked) {
                    holderThread.set(Thread.currentThread())
                    entered.complete(Unit)
                    release.await(10, TimeUnit.SECONDS)
                }
            entered.await()
            try {
                // The other lane's connection goes on: many turns, each a hand-off back to its thread.
                withTimeout(5.seconds) { repeat(1000) { withContext(other) { } } }
                // One pinned to the blocked lane waits its turn: it is the blocked lane's own thread, which is held by the turn above,
                // and a thread runs one turn at a time, so it can only run once that turn has ended.
                val waitingThread =
                    java.util.concurrent.atomic
                        .AtomicReference<Thread?>(null)
                val ranAt =
                    java.util.concurrent.atomic
                        .AtomicInteger()
                val waiting =
                    launch(alsoBlocked) {
                        waitingThread.set(Thread.currentThread())
                        ranAt.set(order.incrementAndGet())
                    }
                releasedAt.set(order.incrementAndGet())
                release.countDown()
                withTimeout(5.seconds) { waiting.join() }
                assertSame(holderThread.get(), waitingThread.get(), "a connection pinned to the blocked lane runs on its thread")
                assertTrue(ranAt.get() > releasedAt.get(), "a connection on the blocked lane ran after the blocking turn was released")
            } finally {
                release.countDown()
                holder.join()
            }
        }

    @Test
    fun noThreadBeforeTheFirstTaskAndNoneOnceIdle() =
        runBlocking {
            val pumps = Pumps(2, idle = 50.milliseconds, name = "pumps-idle")
            val lane = pumps.pin()
            assertEquals(emptyList(), threadsNamed("pumps-idle"), "made, never used: no thread")
            withContext(lane) { }
            assertEquals(1, threadsNamed("pumps-idle").size, "the first task starts its lane's thread only")
            withTimeout(5.seconds) { while (threadsNamed("pumps-idle").isNotEmpty()) kotlinx.coroutines.delay(10.milliseconds) }
            withContext(lane) { }
            assertEquals(1, threadsNamed("pumps-idle").size, "a task after the idle exit starts the thread again")
        }
}
