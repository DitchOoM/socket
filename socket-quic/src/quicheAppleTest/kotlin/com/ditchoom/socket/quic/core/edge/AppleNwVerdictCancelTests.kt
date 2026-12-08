@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.ApplePosixUdp
import com.ditchoom.socket.quic.NwConnection
import com.ditchoom.socket.quic.NwCreated
import com.ditchoom.socket.quic.NwTeardown
import com.ditchoom.socket.quic.core.udp.NwLife
import com.ditchoom.socket.testkit.flight.recordedBlocking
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
import kotlin.time.Duration.Companion.seconds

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
                val gate = Gate()
                val waiting = CoroutineScope(gate).async { connection.verdict(NwLife()) }
                gate.runAll()
                // The ready verdict resumed the wait: its continuation sits in the gate, not yet run.
                withTimeout(5.seconds) { while (gate.waiting() == 0) delay(5) }
                waiting.cancel()
                gate.runAll()
                assertTrue(waiting.isCancelled, "the wait ended cancelled")
                withTimeout(5.seconds) { while (connection.teardown() !is NwTeardown.Cancelled) delay(5) }
            } finally {
                connection.cancel()
                close(peer)
            }
        }

    /** A dispatcher that runs nothing until told: what a resume dispatches waits in it. */
    private class Gate : CoroutineDispatcher() {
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

        fun runAll() {
            while (true) {
                val now = queued.load()
                if (now.isEmpty()) return
                if (queued.compareAndSet(now, emptyList())) now.forEach { it.run() }
            }
        }
    }
}
