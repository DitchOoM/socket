@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.ApplePosixUdp
import com.ditchoom.quic.quiche.NwConnection
import com.ditchoom.quic.quiche.NwCreated
import com.ditchoom.quic.quiche.NwTeardown
import com.ditchoom.quic.quiche.core.udp.NwLife
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import platform.posix.close
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A Network.framework connection that became ready while its wait was being cancelled: the ready verdict is resumed, but
 * the waiting coroutine is cancelled before it runs. The wait's cancel handler still runs, as the cancelled resume
 * delivers the cancellation to it, and the connection is cancelled.
 *
 * The order is forced, not timed: the connection is started only after the wait is suspended, so the verdict can only
 * resume a suspended wait. (A verdict that landed before the suspension completes the wait without a dispatch, and
 * nothing is left to cancel.) The test waits for the dispatch itself, not for a pause or a poll.
 */
class AppleNwVerdictCancelTests {
    @Test
    fun aConnectionReadyAsItsWaitIsCancelledIsCancelled() =
        recordedBlocking {
            val peer = ApplePosixUdp.openBoundLoopbackSocket()
            val connection = assertIs<NwCreated.Created>(NwConnection.create("127.0.0.1", ApplePosixUdp.boundPortOf(peer))).connection
            try {
                val gate = Gate()
                val cancelled = CompletableDeferred<Unit>()
                val held = AtomicReference<(() -> Unit)?>(null)
                val waiting =
                    CoroutineScope(gate).async {
                        connection.verdict(NwLife()) { toStart, changed ->
                            // Held: the connection starts when the test says, once this wait is suspended.
                            held.store {
                                toStart.start { change ->
                                    changed(change)
                                    if (change.state == NW_CANCELLED) cancelled.complete(Unit)
                                }
                            }
                        }
                    }
                gate.runQueued()
                val start = assertNotNull(held.load(), "the wait asked for the connection to start")
                assertEquals(0, gate.waiting(), "the wait is suspended and nothing is dispatched: the connection has not started")
                val resumed = gate.watch()
                start()
                // The ready verdict resumed the wait: its continuation sits in the gate, not yet run.
                withTimeout(5.seconds) { resumed.await() }
                waiting.cancel()
                gate.runQueued()
                assertTrue(waiting.isCancelled, "the wait ended cancelled")
                withTimeout(5.seconds) { cancelled.await() }
                assertTrue(connection.teardown() is NwTeardown.Cancelled, "the connection reports cancelled")
            } finally {
                connection.cancel()
                close(peer)
            }
        }

    /** A dispatcher that runs nothing until told: what a resume dispatches waits in it. */
    private class Gate : CoroutineDispatcher() {
        private val queued = AtomicReference<List<Runnable>>(emptyList())
        private val watcher = AtomicReference<CompletableDeferred<Unit>?>(null)

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            while (true) {
                val now = queued.load()
                if (queued.compareAndSet(now, now + block)) break
            }
            watcher.load()?.complete(Unit)
        }

        /** Completed by the next dispatch after this call, from whichever thread makes it. */
        fun watch(): CompletableDeferred<Unit> = CompletableDeferred<Unit>().also { watcher.store(it) }

        fun waiting(): Int = queued.load().size

        /** Runs what is queued now, once: a dispatch that arrives while a batch runs belongs to the next call. */
        fun runQueued() {
            while (true) {
                val now = queued.load()
                if (queued.compareAndSet(now, emptyList())) {
                    now.forEach { it.run() }
                    return
                }
            }
        }
    }

    private companion object {
        /** `nw_connection_state_cancelled`. */
        const val NW_CANCELLED = 5
    }
}
