package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.StreamSend
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.readEach
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.AllocationWindows
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.fail

private val realClock = RealClock(RealTime.Cost)

/**
 * What a value sent on a stream allocates on the sender's thread: a small value is encoded in place into the open chunk
 * of the stream's send queue, so a send that joins it allocates nothing. A round of [PER_ROUND] sends fills a third of a
 * chunk, so most rounds take no fresh one: the least of [ROUNDS] rounds is pinned at 0 B.
 */
class StreamValueAllocationTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aSmallValueThatJoinsTheOpenChunkAllocatesNothing() = joining(Framed)

    /** A size an encoder states as a plain Int is read without a box: the send still allocates nothing. */
    @Test
    fun aSmallValueWhoseSizeIsStatedAsAnIntAllocatesNothing() = joining(SizedFramed)

    private fun joining(encoder: Encoder<String>) =
        recordedBlocking {
            withCoreServer(realClock, onConnection = { core ->
                core.public().acceptEachStream {
                    ValueSendTests.receiveOf(this).seam.readEach { it.position(it.limit()) }
                }
            }) { server ->
                val client = connectCore(realClock, server.port, loops = loops).connection.public()
                val (send, _) = client.open().getOrElse { fail("no stream was opened: $it") }
                assertSame(send.seam, send.seam, "the seam is made once, not per send, whatever the JIT removes")
                val value = "v".repeat(SMALL)
                val self = Thread.currentThread().id
                // Each round adds up the windows of its sends (the wait for room between them is outside every window).
                val rounds =
                    AllocationWindows.phasesOn(self, ROUNDS, 1, warm = WARM_UP / PER_ROUND) { round ->
                        repeat(PER_ROUND) { sent(send, value, encoder, round) }
                    }
                println(
                    "[stream value send allocation, ${encoder::class.simpleName}] $PER_ROUND sends of $SMALL B: ${rounds.all(
                        0,
                    ).joinToString()} B",
                )
                assertEquals(
                    GATE,
                    rounds.smallest(0),
                    "a value that joins the open chunk allocates nothing: ${rounds.all(0).joinToString()} B",
                )
                client.close()
            }
        }

    /** Sends [value] whole, waiting for room as it must; the send that took it is a window of [round]. */
    private suspend fun sent(
        send: QuicSendStream,
        value: String,
        encoder: Encoder<String>,
        round: AllocationWindows.Phases,
    ) {
        while (true) {
            var answer: Any? = null
            round.measure(0) { answer = send.seam.tryWriteValue(value, encoder) }
            val sent = answer
            when (sent) {
                StreamSend.Queued -> return
                is NotNow.WindowFull -> sent.awaitRoom()
                else -> fail("not sent: $sent")
            }
        }
    }

    private companion object {
        const val GATE = 0L
        const val SMALL = 48
        const val WARM_UP = 5_000
        const val ROUNDS = 16
        const val PER_ROUND = 100
    }
}
