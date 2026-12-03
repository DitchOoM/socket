package com.ditchoom.socket.quic.core.edge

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
import kotlin.test.fail

/**
 * What a value sent on a stream allocates on the sender's thread: a small value is encoded in place into the open chunk
 * of the stream's send queue, so a send that joins it allocates nothing. Pinned at 0 B, the least of [ROUNDS] rounds.
 */
class StreamValueAllocationTests {
    private val loops = LoopSet(1, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aSmallValueThatJoinsTheOpenChunkAllocatesNothing() =
        recordedBlocking {
            withCoreServer(onConnection = { core ->
                core.public().handleStreams { incoming ->
                    ValueSendTests.receiveOf(incoming).readEach { it.position(it.limit()) }
                }
            }) { server ->
                val client = connectCore(server.port, loops = loops).connection.public()
                val (send, _) = client.openStream().getOrElse { fail("no stream was opened: $it") }
                val value = "v".repeat(SMALL)
                repeat(WARM_UP) { sent(send, value) }
                val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
                val self = Thread.currentThread().id
                val rounds =
                    LongArray(ROUNDS) {
                        var allocated = 0L
                        repeat(PER_ROUND) { allocated += sent(send, value) { threads.getThreadAllocatedBytes(self) } }
                        allocated
                    }
                println("[stream value send allocation] $PER_ROUND sends of $SMALL B: ${rounds.joinToString()} B")
                assertEquals(GATE, rounds.min(), "a value that joins the open chunk allocates nothing: ${rounds.joinToString()} B")
                client.close()
            }
        }

    /** Sends [value] whole, waiting for room as it must; answers what [counter] counted across the send that took it. */
    private suspend fun sent(
        send: QuicSendStream,
        value: String,
        counter: () -> Long = { 0L },
    ): Long {
        while (true) {
            val before = counter()
            val sent = send.trySend(value, Framed)
            val after = counter()
            when (sent) {
                StreamSend.Sent -> return after - before
                is StreamSend.NotSent.WindowFull -> sent.awaitRoom()
                else -> fail("not sent: $sent")
            }
        }
    }

    private companion object {
        const val GATE = 0L
        const val SMALL = 48
        const val WARM_UP = 5_000
        const val ROUNDS = 8
        const val PER_ROUND = 500
    }
}
