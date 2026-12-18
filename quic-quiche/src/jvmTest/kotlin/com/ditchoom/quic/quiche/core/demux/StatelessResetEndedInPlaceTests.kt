@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.testkit.TrackingBufferFactory
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.writeFully
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.edge.ConnectionPhase
import com.ditchoom.quic.quiche.core.edge.CoreServer
import com.ditchoom.quic.quiche.core.edge.LOOP_THREAD
import com.ditchoom.quic.quiche.core.edge.connectCore
import com.ditchoom.quic.quiche.core.edge.coreServe
import com.ditchoom.quic.quiche.core.edge.coreTestOptions
import com.ditchoom.quic.quiche.core.edge.openStream
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.core.sched.sendRuleOfThisRuntime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SendBatchResult
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A client that a stateless reset ended gives everything it took back without its caller closing it, also when the reset
 * reaches it while the caller that wrote the datagram it answers is still inside the connection. Then the caller, not the
 * loop, takes the reset in and ends the connection; the loop is not woken by it, and the endpoint, which only a pass of the
 * loop lets leave, kept its socket addresses and ids for good.
 *
 * The order is forced, not hoped for: the caller's send returns only after the loop has copied the reset for that caller.
 */
class StatelessResetEndedInPlaceTests {
    @Test
    fun aResetTakenInByTheCallerStillLetsTheEndedClientGiveEverythingBack() =
        recordedBlocking {
            // Where sends go by the loop (macOS) no caller is ever inside a send: the case does not exist there.
            if (sendRuleOfThisRuntime == SendRule.ByLoop) return@recordedBlocking
            // Whether the caller's own send carries the stream's datagram is the connection's to decide (the loop may be inside it
            // and send instead); an attempt where it did not has nothing to force and is made again. An attempt where it did must
            // end with everything given back, which is what is asserted.
            var forced = false
            var attempts = 0
            while (!forced && attempts < ATTEMPTS) {
                attempts++
                forced = attempt()
            }
            assertTrue(forced, "a caller sent the stream's datagram in $ATTEMPTS attempts")
        }

    /** One run: true when the caller's send was held until the reset was copied for it, after which the client gave all back. */
    private suspend fun attempt(): Boolean {
        val key = ResetKey.Shared.drawn()
        val muted = AtomicReference(Muting.Speaking)
        val first = serve(ServerConfig(statelessReset = key), loopbackV4()) { MutedIo(it, muted) }
        val gate = ResetHeldBack()
        val memory = leakedMemory() as TrackingBufferFactory
        val client = connectCore(first.port, factory = memory, wrapIo = { HeldBackIo(it, gate) })
        muted.store(Muting.Muted)
        first.close()
        val second = serve(ServerConfig(statelessReset = key), loopbackV4(first.port)) { it }
        try {
            val stream = client.connection.openStream()
            val payload =
                BufferPool.io.allocate(PAYLOAD.bytes).apply {
                    writeBytes(ByteArray(PAYLOAD))
                    resetForRead()
                }
            gate.arm(client.conn.counts)
            stream.writeFully(payload, WAIT)
            val closed =
                withTimeout(WAIT) {
                    client.connection.state
                        .filterIsInstance<ConnectionPhase.Closed>()
                        .first()
                }
            assertEquals<QuicConnectionEnd>(QuicConnectionEnd.Network.NoErrorRecorded, closed.end, "the reset ended the client")
            val left = memory.awaitReturned(WAIT).runs
            assertTrue(
                left.isEmpty(),
                "the ended client gave its memory back (reset taken in by the caller: ${gate.held()}); still out: ${left.size}",
            )
            return gate.held()
        } finally {
            second.close()
        }
    }

    /**
     * The first send a caller makes after [arm] is held, with the caller inside the connection, until the reset that answers
     * it has reached the loop and been copied for that caller ([ConnCounts.datagramsCopied]). Sends of the loop are never held.
     */
    private class ResetHeldBack {
        private val armed =
            java.util.concurrent.atomic
                .AtomicBoolean(false)
        private val copiedFor =
            java.util.concurrent.atomic
                .AtomicReference<ConnCounts?>(null)
        private val waited =
            java.util.concurrent.atomic
                .AtomicBoolean(false)

        fun arm(counts: ConnCounts) {
            copiedFor.set(counts)
            armed.set(true)
        }

        fun held(): Boolean = waited.get()

        fun afterSend() {
            if (Thread.currentThread().name.startsWith(LOOP_THREAD) || !armed.compareAndSet(true, false)) return
            val counts = copiedFor.get() ?: return
            val limit = System.nanoTime() + WAIT_SECONDS * 1_000_000_000L
            while (counts.datagramsCopied == 0L && System.nanoTime() < limit) {
                java.util.concurrent.locks.LockSupport
                    .parkNanos(100_000L)
            }
            waited.set(counts.datagramsCopied > 0L)
        }
    }

    private class HeldBackIo(
        private val real: DatagramBatchIo,
        private val gate: ResetHeldBack,
    ) : DatagramBatchIo by real {
        override fun send(batch: SendBatch): SendBatchResult = real.send(batch).also { gate.afterSend() }
    }

    private suspend fun serve(
        config: ServerConfig,
        bind: PathKey,
        wrapIo: (DatagramBatchIo) -> DatagramBatchIo,
    ): CoreServer =
        coreServe(
            mismatch = MismatchResponse.Fail,
            bind = bind,
            tls = platformTlsConfig(),
            options = coreTestOptions,
            factory = leakedMemory(),
            api = platformQuicheApi(),
            readPolicy = Deadline.Within(WAIT),
            writePolicy = Deadline.Within(WAIT),
            config = config,
            wrapIo = wrapIo,
            stack = testNetStack,
        )

    private companion object {
        val WAIT = 5.seconds
        const val WAIT_SECONDS = 5L
        const val PAYLOAD = 64
        const val ATTEMPTS = 40
    }
}
