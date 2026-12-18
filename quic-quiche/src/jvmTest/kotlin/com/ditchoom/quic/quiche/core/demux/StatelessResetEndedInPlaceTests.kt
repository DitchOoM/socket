@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.testkit.Origin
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
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.observe.LoopCounts
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.time.MonotonicClock
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SendBatchResult
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.AfterTest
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
 * The wake the caller owes the loop is asserted directly ([com.ditchoom.quic.quiche.core.observe.ConnCounts.endsLeftToLoop]): the
 * memory check below follows from it, but any other wake of the loop (a deadline, a late datagram) lets the endpoint leave anyway,
 * so on the unfixed code alone it is not always red.
 *
 * Every step of the order is forced, on any host (the loops are built to send in place whatever the host's own rule):
 * the loop's pass is held before it reads, so the caller's write enters the connection and sends in place; the loop is let go
 * only once that send went out, and the caller leaves its send only after the loop copied the reset for it and went back to sleep. Nothing else
 * wakes the loop: the connection has no datagram left to send and an end disarms its timer.
 */
class StatelessResetEndedInPlaceTests {
    private val loops = LoopSet(1, sends = SendRule.InPlace, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aResetTakenInByTheCallerStillLetsTheEndedClientGiveEverythingBack() =
        recordedBlocking {
            val key = ResetKey.Shared.drawn()
            val muted = AtomicReference(Muting.Speaking)
            val first = serve(ServerConfig(statelessReset = key), loopbackV4()) { MutedIo(it, muted) }
            val gate = ResetHeldBack()
            val memory = leakedMemory() as TrackingBufferFactory
            val client = connectCore(first.port, factory = memory, loops = loops, wrapIo = { HeldBackIo(it, gate) })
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
                // The loop's next pass is held where it begins, before it reads the socket: out of the connection, so the
                // caller's write enters it and sends the stream's datagram itself.
                val loopHeld = CountDownLatch(1)
                val loopGoes = CountDownLatch(1)
                client.loop.port.arm(MonotonicClock.now()) {
                    loopHeld.countDown()
                    loopGoes.await(WAIT_SECONDS, TimeUnit.SECONDS)
                }
                try {
                    assertTrue(loopHeld.await(WAIT_SECONDS, TimeUnit.SECONDS), "the loop's pass is held before it reads")
                    gate.arm(client.conn.counts, client.loop.counts)
                    val write = async(Dispatchers.Default) { stream.writeFully(payload, WAIT) }
                    assertTrue(gate.sentByCaller.await(WAIT_SECONDS, TimeUnit.SECONDS), "the caller sent the stream's datagram in place")
                    loopGoes.countDown()
                    val closed =
                        withTimeout(WAIT) {
                            client.connection.state
                                .filterIsInstance<ConnectionPhase.Closed>()
                                .first()
                        }
                    assertEquals<QuicConnectionEnd>(QuicConnectionEnd.Network.NoErrorRecorded, closed.end, "the reset ended the client")
                    write.cancel()
                } finally {
                    loopGoes.countDown()
                }
                assertTrue(gate.held(), "the caller was still inside its send when the loop copied the reset for it")
                // The property itself, which another wake of the loop (a deadline, a late datagram) can hide from the memory check below:
                // the caller that ended the connection and left it asked the loop to serve it, once.
                assertEquals(
                    1L,
                    client.conn.counts.endsLeftToLoop,
                    "the caller that ended the connection asked the loop to let its endpoint leave " +
                        "(copied for it: ${client.conn.counts.datagramsCopied}, in place ${client.conn.counts.enteredInPlace}, " +
                        "handed to the loop ${client.conn.counts.handedToLoop})",
                )
                // What the loop took for its own life (LoopSet.start: receive slots, batches) is the loop's until it stops; it is not
                // the connection's, and the loop must stay up: it is what lets the endpoint leave.
                val left =
                    memory.awaitReturned(WAIT).runs.filter { run ->
                        ((run.handles.firstOrNull()?.origin as? Origin.Stack)?.frames.orEmpty()).none { it.contains(".LoopSet.start(") }
                    }
                assertTrue(
                    left.isEmpty(),
                    "the ended client gave its memory back (reset taken in by the caller); still out: ${left.size}, taken at " +
                        left
                            .groupingBy { run ->
                                ((run.handles.firstOrNull()?.origin as? Origin.Stack)?.frames.orEmpty())
                                    .firstOrNull { it.startsWith("com.ditchoom.quic") } ?: "(not recorded)"
                            }.eachCount(),
                )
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

        private val loopCounts =
            java.util.concurrent.atomic
                .AtomicReference<LoopCounts?>(null)

        fun arm(
            counts: ConnCounts,
            loop: LoopCounts,
        ) {
            loopCounts.set(loop)
            copiedFor.set(counts)
            armed.set(true)
        }

        fun held(): Boolean = waited.get()

        val sentByCaller = CountDownLatch(1)

        fun afterSend() {
            if (Thread.currentThread().name.startsWith(LOOP_THREAD) || !armed.compareAndSet(true, false)) return
            val counts = copiedFor.get() ?: return
            sentByCaller.countDown()
            val limit = System.nanoTime() + WAIT_SECONDS * 1_000_000_000L
            val loop = loopCounts.get() ?: return
            // Held until the reset was copied for this caller AND the loop's pass that copied it is over and the loop sleeps (each pass
            // ends in a wait, so the counts are level): from then on nothing wakes the loop but what the caller's leaving does.
            while ((counts.datagramsCopied == 0L || loop.waits != loop.passes) && System.nanoTime() < limit) {
                java.util.concurrent.locks.LockSupport
                    .parkNanos(100_000L)
            }
            waited.set(counts.datagramsCopied > 0L && loop.waits == loop.passes)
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
    }
}
