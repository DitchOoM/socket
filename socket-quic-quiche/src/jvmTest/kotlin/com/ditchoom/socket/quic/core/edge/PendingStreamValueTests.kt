package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.socket.quic.QuicConnection
import com.ditchoom.socket.quic.QuicSendStream
import com.ditchoom.socket.quic.StreamSend
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.testing.testNetStack
import com.ditchoom.socket.quic.getOrElse
import com.ditchoom.socket.quic.readEach
import com.ditchoom.socket.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import java.lang.management.ManagementFactory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Pending: what a stream's send owes once its outbox encodes in place and takes bytes whole. Run by `pendingTest`, not
 * the gate. A small value joins the open chunk with no allocation (A2); `trySend(bytes)` takes all or none and `write`
 * never moves the caller's buffer (A3).
 */
class PendingStreamValueTests {
    private val loops = LoopSet(1, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aSmallValueThatJoinsTheOpenChunkAllocatesNothing() =
        withDrainedStream { send ->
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
            assertEquals(0L, rounds.min(), "a value that joins the open chunk allocates nothing: ${rounds.joinToString()} B")
        }

    @Test
    fun aTrySendOfBytesTakesAllOfThemOrNoneAndNeverMovesThem() =
        withHeldStream { send ->
            val payload = ValueSendTests.bytes(ByteArray(LARGE) { it.toByte() })
            val sent = send.trySend(payload)
            assertTrue(sent === StreamSend.Sent || sent is StreamSend.NotSent.WindowFull, "answered $sent")
            assertEquals(0, payload.position(), "the caller's buffer moved by ${payload.position()} B")
        }

    @Test
    fun aWriteNeverMovesTheCallersBuffer() =
        withDrainedStream { send ->
            val payload = ValueSendTests.bytes(ByteArray(SMALL) { it.toByte() })
            assertSame<StreamWrite>(StreamWrite.Written, send.write(payload, policy = WritePolicy.UntilClosed))
            assertEquals(0, payload.position(), "the caller's buffer moved by ${payload.position()} B")
        }

    /** Sends [value] whole, waiting for room as it must; answers what [counter] counted across the sends that took it. */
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

    /** A stream whose peer reads everything as it arrives. */
    private fun withDrainedStream(body: suspend (QuicSendStream) -> Unit) =
        recordedBlocking {
            withCoreServer(onConnection = { core ->
                core.public().handleStreams { incoming ->
                    ValueSendTests.receiveOf(incoming).readEach { it.position(it.limit()) }
                }
            }) { server ->
                val client = connect(server.port)
                val (send, _) = client.openStream().getOrElse { fail("no stream was opened: $it") }
                body(send)
                client.close()
            }
        }

    /** A stream whose peer reads nothing until the test ends. */
    private fun withHeldStream(body: suspend (QuicSendStream) -> Unit) =
        recordedBlocking {
            val done = CompletableDeferred<Unit>()
            withCoreServer(onConnection = { core -> core.public().handleStreams { done.await() } }) { server ->
                val client = connect(server.port)
                val (send, _) = client.openStream().getOrElse { fail("no stream was opened: $it") }
                body(send)
                done.complete(Unit)
                client.close()
            }
        }

    private suspend fun connect(port: Int): QuicConnection = connectCore(port, loops = loops).connection.public()

    private companion object {
        const val SMALL = 48
        const val LARGE = 256 * 1_024
        const val WARM_UP = 5_000
        const val ROUNDS = 8
        const val PER_ROUND = 500
    }
}
