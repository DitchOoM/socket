package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.HeldTime
import com.ditchoom.quic.quiche.core.testing.rescuing
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SendBatchResult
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
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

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
            withCoreEchoServer { server ->
                val held = HeldTime(loadQuicheApi())
                val loops = LoopSet(1, clock = held, stack = testNetStack)
                val loss = LoseNextSend()
                try {
                    val client = connectCore(server.port, loops = loops, api = held.api, wrapIo = { LosingIo(it, loss) })
                    val stream = client.connection.openStream()
                    val payload = Random(3).nextBytes(200)
                    assertContentEquals(payload, echoOver(stream, payload))
                    held.hold()
                    loss.armed.set(true)
                    val echo = async(Dispatchers.IO) { echoOver(stream, payload) }
                    loss.lost.await()
                    // The only datagram that could carry the answer is gone, so the echo cannot have finished: not a guess about timing.
                    assertFalse(echo.isCompleted, "the echo finished although its request was lost")
                    held.advance(PAST_THE_PROBE_TIMEOUT)
                    assertContentEquals(payload, withTimeout(30.seconds) { echo.await() })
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
            withCoreEchoServer { server ->
                val held = HeldTime(loadQuicheApi())
                val loops = LoopSet(1, clock = held, stack = testNetStack)
                val loss = LoseNextSend()
                try {
                    val client = connectCore(server.port, loops = loops, api = held.api, wrapIo = { LosingIo(it, loss) })
                    val stream = client.connection.openStream()
                    val payload = Random(5).nextBytes(200)
                    assertContentEquals(payload, echoOver(stream, payload))
                    held.hold()
                    val counts = client.loop.counts
                    loss.armed.set(true)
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

    /** Swallows the first datagram the client sends once [armed]: the batch is reported taken and never reaches the network. */
    private class LoseNextSend {
        val armed = AtomicBoolean(false)
        val lost = CompletableDeferred<Unit>()
    }

    private class LosingIo(
        private val real: DatagramBatchIo,
        private val loss: LoseNextSend,
    ) : DatagramBatchIo by real {
        override fun send(batch: SendBatch): SendBatchResult {
            if (loss.armed.compareAndSet(true, false)) {
                loss.lost.complete(Unit)
                return SendBatchResult.AllTaken
            }
            return real.send(batch)
        }
    }

    private companion object {
        val PAST_THE_PROBE_TIMEOUT = 60.milliseconds
        val QUIET = 200.milliseconds
    }
}
