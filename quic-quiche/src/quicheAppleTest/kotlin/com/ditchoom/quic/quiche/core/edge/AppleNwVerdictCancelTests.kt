@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.ApplePosixUdp
import com.ditchoom.quic.quiche.NwConnection
import com.ditchoom.quic.quiche.NwCreated
import com.ditchoom.quic.quiche.NwTeardown
import com.ditchoom.quic.quiche.core.udp.NwLife
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import platform.posix.close
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A Network.framework connection that became ready while its wait was being cancelled: the ready verdict is resumed, but
 * the waiting coroutine is cancelled before it runs. The wait's cancel handler still runs, as the cancelled resume
 * delivers the cancellation to it, and the connection is cancelled.
 */
class AppleNwVerdictCancelTests {
    @Test
    fun aConnectionReadyAsItsWaitIsCancelledIsCancelled() =
        recordedBlocking {
            val peer = ApplePosixUdp.openBoundLoopbackSocket()
            val connection = assertIs<NwCreated.Created>(NwConnection.create("127.0.0.1", ApplePosixUdp.boundPortOf(peer))).connection
            try {
                // The thread that runs the gate is descheduled for 200 ms after each batch it runs, as a loaded runner's can be:
                // Network.framework's ready verdict, which takes about a millisecond, lands in that pause.
                val gate = Gate(pause = 200.milliseconds)
                val waiting = CoroutineScope(gate).async { connection.verdict(NwLife()) }
                gate.runQueued()
                // The ready verdict resumed the wait: its continuation sits in the gate, not yet run (the pause above lets it land
                // before this thread looks, which a run-until-empty loop would have run).
                withTimeout(5.seconds) { while (gate.waiting() == 0) delay(5) }
                waiting.cancel()
                gate.runQueued()
                assertTrue(waiting.isCancelled, "the wait ended cancelled")
                withTimeout(5.seconds) { while (connection.teardown() !is NwTeardown.Cancelled) delay(5) }
            } finally {
                connection.cancel()
                close(peer)
            }
        }

    /** A dispatcher that runs nothing until told: what a resume dispatches waits in it. */
    private class Gate(
        private val pause: Duration,
    ) : CoroutineDispatcher() {
        private val queued = AtomicReference<List<Runnable>>(emptyList())

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            while (true) {
                val now = queued.load()
                if (queued.compareAndSet(now, now + block)) return
            }
        }

        fun waiting(): Int = queued.load().size

        private fun delayThread(pause: Duration) {
            val until = TimeSource.Monotonic.markNow() + pause
            while (until.hasNotPassedNow()) Unit
        }

        /**
         * Runs what is queued now, once. Not until the queue is empty: a verdict Network.framework resumes while a batch runs
         * (or while the thread that runs it is descheduled) belongs to the next call, and a loop would run it unseen.
         */
        fun runQueued() {
            while (true) {
                val now = queued.load()
                if (queued.compareAndSet(now, emptyList())) {
                    now.forEach { it.run() }
                    if (pause > Duration.ZERO) delayThread(pause)
                    return
                }
            }
        }
    }
}
