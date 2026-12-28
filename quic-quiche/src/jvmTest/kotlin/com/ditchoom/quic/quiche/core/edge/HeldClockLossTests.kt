package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.quic.quiche.core.demux.echoStream
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.demux.withCoreStreamServer
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.HeldTime
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.rescuing
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.BatchSent
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.loadQuicheApi
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * Why `CoreWorkCountAllocationTests` can wait 120 s on a loaded host: its held-clock client moves the clock by 100 µs an echo and
 * nothing else, and a datagram the network loses (a full socket buffer on a loaded box) is sent again only after a probe timeout
 * of the connection's own clock. Forced here: the client's next datagram is swallowed, and the echo cannot finish until the
 * held clock moves past the probe timeout, however long the host waits.
 */
class HeldClockLossTests {
    @Test
    fun anEchoWhoseRequestWasLostFinishesOnlyOnceTheHeldClockMoves() =
        recordedBlocking {
            val loss = LoseNextSend()
            withCoreEchoServer(realClock) { server ->
                val held = HeldTime(loadQuicheApi())
                val loops = LoopSet(1, clock = held, stack = testNetStack)
                try {
                    val client = connectCore(realClock, server.port, loops = loops, api = held.api, wrapIo = { LosingIo(it, loss) })
                    val stream = client.connection.openStream()
                    val payload = Random(3).nextBytes(REQUEST_BYTES)
                    assertContentEquals(payload, echoOver(stream, payload))
                    held.hold()
                    loss.armed.set(true)
                    val echo = async(Dispatchers.IO) { echoOver(stream, payload) }
                    loss.lost.await()
                    // The only datagram that could carry the answer is gone, so the echo cannot have finished: not a guess about timing.
                    assertFalse(echo.isCompleted, "the echo finished although its request was lost")
                    // By the connection's own timer: the probe timeout grows with the round trips of the handshake, which a slow host makes long.
                    val counts = client.loop.counts
                    val echoed =
                        withTimeout(30.seconds) {
                            held.rescuing(QUIET, { counts.datagramsIn + counts.datagramsOut }) { echo.await() }
                        }
                    assertContentEquals(payload, echoed)
                } finally {
                    loops.close()
                }
            }
        }

    /**
     * The system answers a send with "port unreachable" when an earlier datagram met a closed port, and does not send the one it was given.
     * It is sent again at once, so the echo finishes while the connection's clock, and with it every timer, stands still.
     */
    @Test
    fun anEchoWhoseRequestWasRefusedForAnEarlierDatagramFinishesOnAHeldClock() =
        recordedBlocking {
            withCoreEchoServer(realClock) { server ->
                val held = HeldTime(loadQuicheApi())
                val loops = LoopSet(1, clock = held, stack = testNetStack)
                val refusal = LoseNextSend(BatchSent.UpTo(0, DatagramRefusal.PeerRefusal.Unreachable.Port))
                try {
                    val client = connectCore(realClock, server.port, loops = loops, api = held.api, wrapIo = { LosingIo(it, refusal) })
                    val stream = client.connection.openStream()
                    val payload = Random(3).nextBytes(REQUEST_BYTES)
                    assertContentEquals(payload, echoOver(stream, payload))
                    held.hold()
                    refusal.armed.set(true)
                    assertContentEquals(payload, withTimeout(30.seconds) { echoOver(stream, payload) })
                    assertTrue(refusal.lost.isCompleted, "precondition: the request was refused")
                } finally {
                    loops.close()
                }
            }
        }

    /**
     * The same loss under [rescuing]: the clock moves to the connection's own timer once the network has been silent, the echo
     * finishes with one retransmission, and the jump is counted, so a counted window can refuse the operation.
     */
    @Test
    fun aLostDatagramCostsOneJumpToTheTimerAndNotAWaitForTheLimit() =
        recordedBlocking {
            withCoreEchoServer(realClock) { server ->
                val held = HeldTime(loadQuicheApi())
                val loops = LoopSet(1, clock = held, stack = testNetStack)
                val loss = LoseNextSend()
                try {
                    val client = connectCore(realClock, server.port, loops = loops, api = held.api, wrapIo = { LosingIo(it, loss) })
                    val stream = client.connection.openStream()
                    val payload = Random(5).nextBytes(REQUEST_BYTES)
                    assertContentEquals(payload, echoOver(stream, payload))
                    held.hold()
                    val counts = client.loop.counts
                    // The network loses the request and not whatever leaves first: what the client still owed (the last echo's ACK, on a
                    // slow host) once was the datagram swallowed, and the request got through with no jump. Forced here by a byte nobody
                    // waits for.
                    val aside = client.connection.openStream()
                    loss.armed.set(true)
                    aside.writeFullyFreeing(oneByte(), 30.seconds)
                    loss.left.await()
                    val echoed =
                        withTimeout(30.seconds) {
                            held.rescuing(QUIET, { counts.datagramsIn + counts.datagramsOut }) { echoOver(stream, payload) }
                        }
                    assertContentEquals(payload, echoed)
                    assertEquals(1, held.jumps.get(), "one lost datagram, one jump to the timer")
                } finally {
                    loops.close()
                }
            }
        }

    /**
     * The answer is late and not lost: the request was acknowledged, so the client has nothing in flight and only the peer can go on. The
     * clock stays, however long the network is silent, and the echo ends as itself. The peer answers here once the silence was noticed.
     */
    @Test
    fun aLateAnswerMovesNoClock() =
        recordedBlocking {
            val noticed = CompletableDeferred<Unit>()
            val held = HeldTime(loadQuicheApi())
            withCoreStreamServer(
                realClock,
                onStream = { stream ->
                    if (held.isHeld) noticed.await()
                    echoStream(stream, 30.seconds)
                },
            ) { server ->
                val loops = LoopSet(1, clock = held, stack = testNetStack)
                try {
                    val client = connectCore(realClock, server.port, loops = loops, api = held.api)
                    val payload = Random(7).nextBytes(REQUEST_BYTES)
                    assertContentEquals(payload, echoOver(client.connection.openStream(), payload))
                    held.hold()
                    val counts = client.loop.counts
                    val echoed =
                        withTimeout(30.seconds) {
                            held.rescuing(QUIET, { counts.datagramsIn + counts.datagramsOut }, peersTurn = { noticed.complete(Unit) }) {
                                echoOver(client.connection.openStream(), payload)
                            }
                        }
                    assertContentEquals(payload, echoed)
                } finally {
                    loops.close()
                }
            }
        }

    /** Swallows the first request the client sends once [armed]: its batch is reported taken and never reaches the network. */
    private class LoseNextSend(
        /** What the client is told of it: nothing, or that the system refused it. */
        val told: BatchSent = BatchSent.All,
    ) {
        val armed = AtomicBoolean(false)
        val lost = CompletableDeferred<Unit>()

        /** A batch was handed over since [armed], lost or not. */
        val left = CompletableDeferred<Unit>()
    }

    private class LosingIo(
        private val real: EndpointLinks,
        private val loss: LoseNextSend,
    ) : EndpointLinks by real {
        override fun send(batch: SendBatch): BatchSent {
            val request = (0 until batch.pending).any { batch.lengthOf(it) >= REQUEST_BYTES }
            if (loss.armed.get()) loss.left.complete(Unit)
            if (request && loss.armed.compareAndSet(true, false)) {
                loss.lost.complete(Unit)
                return loss.told
            }
            return real.send(batch)
        }
    }

    private fun oneByte() =
        BufferPool.io
            .allocate(1.bytes)
            .apply { writeByte(1) }
            .also { it.resetForRead() }

    private companion object {
        /** A request's bytes; no datagram without them is as long. */
        const val REQUEST_BYTES = 200
        val QUIET = 200.milliseconds
    }
}
