package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.socket.quic.NotNow
import com.ditchoom.socket.quic.QuicSendStream
import com.ditchoom.socket.quic.StreamSend
import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.testing.testNetStack
import com.ditchoom.socket.quic.getOrElse
import com.ditchoom.socket.quic.readEach
import com.ditchoom.socket.testkit.flight.recordedBlocking
import java.lang.management.ManagementFactory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.fail

/**
 * What a value sent on a stream allocates on the sender's thread: a small value is encoded in place into the open chunk
 * of the stream's send queue, so a send that joins it allocates nothing. A round of [PER_ROUND] sends fills a third of a
 * chunk, so most rounds take no fresh one: the least of [ROUNDS] rounds is pinned at 0 B.
 */
class StreamValueAllocationTests {
    private val loops = LoopSet(1, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aSmallValueThatJoinsTheOpenChunkAllocatesNothing() = joining(Framed)

    /** A size an encoder states as a plain Int is read without a box: the send still allocates nothing. */
    @Test
    fun aSmallValueWhoseSizeIsStatedAsAnIntAllocatesNothing() = joining(SizedFramed)

    private fun joining(encoder: Encoder<String>) =
        recordedBlocking {
            withCoreServer(onConnection = { core ->
                core.public().handleStreams { incoming ->
                    ValueSendTests.receiveOf(incoming).seam.readEach { it.position(it.limit()) }
                }
            }) { server ->
                val client = connectCore(server.port, loops = loops).connection.public()
                val (send, _) = client.openStream().getOrElse { fail("no stream was opened: $it") }
                assertSame(send.seam, send.seam, "the seam is made once, not per send, whatever the JIT removes")
                val value = "v".repeat(SMALL)
                val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
                val self = Thread.currentThread().id
                val counter = Allocated { threads.getThreadAllocatedBytes(self) }
                repeat(WARM_UP) { sent(send, value, encoder, counter) }
                val rounds =
                    LongArray(ROUNDS) {
                        var allocated = 0L
                        repeat(PER_ROUND) { allocated += sent(send, value, encoder, counter) }
                        allocated
                    }
                println(
                    "[stream value send allocation, ${encoder::class.simpleName}] $PER_ROUND sends of $SMALL B: ${rounds.joinToString()} B",
                )
                assertEquals(GATE, rounds.min(), "a value that joins the open chunk allocates nothing: ${rounds.joinToString()} B")
                client.close()
            }
        }

    /** The bytes the sending thread allocated so far, read as a primitive: a `() -> Long` would box each reading. */
    private fun interface Allocated {
        fun now(): Long
    }

    /** Sends [value] whole, waiting for room as it must; answers what [counter] counted across the send that took it. */
    private suspend fun sent(
        send: QuicSendStream,
        value: String,
        encoder: Encoder<String>,
        counter: Allocated,
    ): Long {
        while (true) {
            val before = counter.now()
            val sent = send.seam.tryWriteValue(value, encoder)
            val after = counter.now()
            when (sent) {
                StreamSend.Sent -> return after - before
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
