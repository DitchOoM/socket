@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.testkit.Turn
import com.ditchoom.io.loop.testkit.TurnSignal
import com.ditchoom.io.loop.testkit.awaitBlocking
import com.ditchoom.io.loop.testkit.markTurn
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.edge.ConnectionPhase
import com.ditchoom.quic.quiche.core.edge.CoreServer
import com.ditchoom.quic.quiche.core.edge.LOOP_THREAD
import com.ditchoom.quic.quiche.core.edge.SendsFromInside
import com.ditchoom.quic.quiche.core.edge.connectCore
import com.ditchoom.quic.quiche.core.edge.coreServe
import com.ditchoom.quic.quiche.core.edge.coreTestOptions
import com.ditchoom.quic.quiche.core.edge.openStream
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.observe.ConnCounts
import com.ditchoom.quic.quiche.core.sched.LoopWork
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.core.sched.StreamSteer
import com.ditchoom.quic.quiche.core.testing.HeldClock
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.BatchSent
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.testkit.flight.holdingALoopOnPurpose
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

private val realClock = RealClock(RealTime.ToConvert)

/**
 * A client that a stateless reset ended gives everything it took back without its caller closing it, also when the reset
 * reaches it while the caller that wrote the datagram it answers is still inside the connection. Then the caller, not the
 * loop, takes the reset in and ends the connection, unless it is at its bound; the loop is not woken by it, and the endpoint, which only a pass of the
 * loop lets leave, kept its socket addresses and ids for good.
 *
 * That the memory went back is asserted, and the wake the caller owes the loop too
 * ([com.ditchoom.quic.quiche.core.observe.ConnCounts.endsLeftToLoop], or [com.ditchoom.quic.quiche.core.observe.ConnCounts.workLeftToLoop] at its bound), since any other wake of the loop lets the endpoint leave. The test needs nothing the lanes without the leak kit lack.
 *
 * Every step of the order is forced, on any host (the loops are built to send in place whatever the host's own rule):
 * the loop's pass is held before it reads, so the caller's write enters the connection and sends in place; the loop is let go
 * only once that send went out, and the caller leaves its send only after the loop copied the reset for it and went back to sleep. Nothing else
 * wakes the loop: the connection has no datagram left to send, and an end disarms its timer.
 */
class StatelessResetEndedInPlaceTests {
    private val clock = HeldClock()
    private val loops = LoopSet(1, clock = clock, sends = SendRule.InPlace, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aResetTakenInByTheCallerStillLetsTheEndedClientGiveEverythingBack() = everythingGoesBack(sendTakes = 0L) { it.endsLeftToLoop }

    /** The caller's send took a long step, so it leaves at its bound with the reset queued, and the loop takes it in and ends the connection. */
    @Test
    fun aResetACallerLeftToTheLoopAtItsBoundLetsTheEndedClientGiveEverythingBack() =
        everythingGoesBack(sendTakes = StreamSteer.LONG_STEP_NANOS) { it.workLeftToLoop }

    /** A caller is inside for [sendTakes] by the loop's clock, however long the host takes, as the reset comes. */
    private fun everythingGoesBack(
        sendTakes: Long,
        callerAsks: (ConnCounts) -> Long,
    ) = recordedBlocking {
        val key = ResetKey.Shared.drawn()
        val muted = AtomicReference(Muting.Speaking)
        val first = serve(ServerConfig(statelessReset = key, clocks = realClock.clocks), loopbackV4()) { MutedIo(it, muted) }
        val unheard = AtomicReference(Muting.Speaking)
        val gate = ResetHeldBack()
        val client =
            connectCore(realClock, first.port, factory = leakedMemory(), loops = loops, wrapIo = { HeldBackIo(MutedIo(it, unheard), gate) })
        muted.store(Muting.Muted)
        // Nothing of the client's reaches the port while no server is on it: the system would tell the client's next send that the port was
        // closed instead of sending it, and that send is the one under test. What its loop was sending when it was muted is out once the loop
        // has turned; what its timers send from then on goes nowhere, until the loop is held.
        unheard.store(Muting.Muted)
        assertEquals(
            Turn.Ran,
            client.loop.port
                .markTurn { Behind(it) }
                .awaitBlocking(HANG),
            "the client's last send is out",
        )
        first.close()
        val second = serve(ServerConfig(statelessReset = key, clocks = realClock.clocks), loopbackV4(first.port)) { it }
        try {
            val stream = client.connection.openStream()
            val payload =
                BufferFactory.deterministic().allocate(PAYLOAD.bytes).apply {
                    writeBytes(ByteArray(PAYLOAD))
                    resetForRead()
                }
            // The loop's next pass is held where it begins, before it reads the socket: out of the connection, so the
            // caller's work enters it and sends the stream's datagram itself.
            var asked = 0L
            val loopHeld = CountDownLatch(1)
            val loopGoes = CountDownLatch(1)
            client.loop.port.arm(clock.now()) {
                loopHeld.countDown()
                holdingALoopOnPurpose("the loop's pass is held where it begins, so the caller sends in place") {
                    loopGoes.await(WAIT_SECONDS, TimeUnit.SECONDS)
                }
            }
            try {
                assertTrue(loopHeld.await(WAIT_SECONDS, TimeUnit.SECONDS), "the loop's pass is held before it reads")
                clock.hold()
                unheard.store(Muting.Speaking)
                gate.arm(client.conn.counts, client.loop.port) { clock.moveOn(sendTakes) }
                asked = callerAsks(client.conn.counts)
                val write =
                    async(Dispatchers.Default) { client.conn.submit(SendsFromInside(stream.streamId, payload), CallerPlace.MayEnter) }
                assertTrue(gate.sentByCaller.await(WAIT_SECONDS, TimeUnit.SECONDS), "the caller sent the stream's datagram in place")
                loopGoes.countDown()
                val closed =
                    withTimeout(HANG) {
                        client.connection.state
                            .filterIsInstance<ConnectionPhase.Closed>()
                            .first()
                    }
                assertEquals<QuicConnectionEnd>(QuicConnectionEnd.Network.Unexplained, closed.end, "the reset ended the client")
                write.cancel()
                // The caller's thread is still inside its send, or just past it, when the state turns Closed: what it did after
                // (the hold's result, its ask to the loop) is read only once it has left the connection.
                withTimeout(HANG) { write.join() }
            } finally {
                clock.letGo()
                loopGoes.countDown()
            }
            assertTrue(gate.held(), "the caller was still inside its send when the loop copied the reset for it")
            // Nobody closed the client: its endpoint left the loop, and quiche's memory and its runs went back all the same.
            val unreleased = client.connection.ledgers.liveConns
            withTimeout(HANG) { unreleased.first { it == 0 } }
            // The loop's serve can be asked for by a timer or a datagram too, at any time of the window: that count would move with them.
            // The caller's own ask is counted where it is made, so another wake neither adds to it nor hides a missing one.
            assertEquals(
                asked + 1,
                callerAsks(client.conn.counts),
                "the caller that left asked the loop, once, to serve the connection " +
                    "(copied for it: ${client.conn.counts.datagramsCopied}, in place ${client.conn.counts.enteredInPlace}, " +
                    "handed to the loop ${client.conn.counts.handedToLoop}, ended by it ${client.conn.counts.endsLeftToLoop}, " +
                    "left with work ${client.conn.counts.workLeftToLoop})",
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
        private val port =
            java.util.concurrent.atomic
                .AtomicReference<LoopPort<LoopWork, ConnEnd>?>(null)
        private val onCopied =
            java.util.concurrent.atomic
                .AtomicReference<() -> Unit> {}
        private val waited =
            java.util.concurrent.atomic
                .AtomicBoolean(false)

        fun arm(
            counts: ConnCounts,
            loopPort: LoopPort<LoopWork, ConnEnd>,
            copied: () -> Unit,
        ) {
            onCopied.set(copied)
            port.set(loopPort)
            copiedFor.set(counts)
            armed.set(true)
        }

        fun held(): Boolean = waited.get()

        val sentByCaller = CountDownLatch(1)

        fun afterSend() {
            if (Thread.currentThread().name.startsWith(LOOP_THREAD) || !armed.compareAndSet(true, false)) return
            val counts = copiedFor.get() ?: return
            sentByCaller.countDown()
            // The reset's arrival depends on the network and the host, not on the order under test: only a hang ends this wait early.
            val limit = System.nanoTime() + HANG.inWholeNanoseconds
            // Held until the reset was copied for this caller: it leaves with the reset in its work, and only its own ask can reach the loop.
            while (counts.datagramsCopied == 0L && System.nanoTime() < limit) {
                java.util.concurrent.locks.LockSupport
                    .parkNanos(100_000L)
            }
            if (counts.datagramsCopied > 0L) {
                // The count rises as the loop copies, before the copy is queued for the caller and the caller's entry told: the caller
                // leaves only once the loop ran a work of its own after that, so the copy is in the caller's hands when it goes on.
                val turn = port.get()?.markTurn { Behind(it) }
                waited.set(turn?.awaitBlocking(HANG) == Turn.Ran)
                onCopied.get()()
            }
        }
    }

    /** A work of the loop's own: it runs on the loop thread after the pass that was copying when it was submitted. */
    private class Behind(
        private val signal: TurnSignal,
    ) : LoopWork() {
        override fun run(port: LoopPort<LoopWork, ConnEnd>) = signal.ran()

        override fun gone(end: ConnEnd) = signal.gone()
    }

    private class HeldBackIo(
        private val real: EndpointLinks,
        private val gate: ResetHeldBack,
    ) : EndpointLinks by real {
        override fun send(batch: SendBatch): BatchSent = real.send(batch).also { gate.afterSend() }
    }

    private suspend fun serve(
        config: ServerConfig,
        bind: PeerKey,
        wrapIo: (EndpointLinks) -> EndpointLinks,
    ): CoreServer =
        coreServe(
            mismatch = MismatchResponse.Fail,
            bind = bind,
            tls = platformTlsConfig(),
            options = coreTestOptions.forServer(),
            factory = leakedMemory(),
            api = platformQuicheApi(),
            readPolicy = Deadline.Within(WAIT),
            writePolicy = Deadline.Within(WAIT),
            config = config,
            wrapIo = wrapIo,
            stack = testNetStack,
            clock = realClock,
        )

    private companion object {
        val WAIT = 5.seconds
        val HANG = 60.seconds
        const val WAIT_SECONDS = 5L
        const val PAYLOAD = 64
    }
}
