package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.Deadline
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamSend
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.readEach
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

private val realClock = RealClock(RealTime.LoopbackSocket)

/** Bytes sent on a stream are read in place: `trySend(bytes)` takes all of them or none, and `write` never moves them. */
class StreamBytesSendTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aTrySendOfBytesTakesAllOfThemOrNoneAndNeverMovesThem() =
        withHeldStream { send ->
            val payload = ValueSendTests.bytes(ByteArray(LARGE) { it.toByte() })
            val sent = send.seam.tryWriteValue(payload)
            assertTrue(sent === StreamSend.Queued || sent is NotNow.WindowFull, "answered $sent")
            assertEquals(0, payload.position(), "the caller's buffer moved by ${payload.position()} B")
            payload.freeNativeMemory()
        }

    @Test
    fun aWriteNeverMovesTheCallersBuffer() =
        withDrainedStream { send ->
            val payload = ValueSendTests.bytes(ByteArray(SMALL) { it.toByte() })
            assertSame<StreamWrite>(StreamWrite.Written, send.seam.write(payload, policy = Deadline.UntilClosed))
            assertEquals(0, payload.position(), "the caller's buffer moved by ${payload.position()} B")
            payload.freeNativeMemory()
        }

    @Test
    fun aWriteThatWaitsForRoomNeverMovesTheCallersBufferAndItsBytesArriveInOrder() {
        val content = ByteArray(LARGE) { (it * 7).toByte() }
        withCollectingStream { send, received ->
            val payload = ValueSendTests.bytes(content)
            assertSame<StreamWrite>(StreamWrite.Written, send.seam.write(payload, SendEnd.Finish, Deadline.UntilClosed))
            assertEquals(0, payload.position(), "the caller's buffer moved by ${payload.position()} B")
            assertEquals(LARGE, payload.limit(), "the caller's limit changed")
            assertContentEquals(content, received())
            payload.freeNativeMemory()
        }
    }

    /** A stream whose peer keeps every byte until our FIN, then hands them over. */
    private fun withCollectingStream(body: suspend (QuicSendStream, suspend () -> ByteArray) -> Unit) =
        recordedBlocking {
            val got = CompletableDeferred<ByteArray>()
            withCoreServer(realClock, onConnection = { core ->
                core.public().acceptEachStream {
                    val kept = ByteArrayOutputStream()
                    ValueSendTests.receiveOf(this).seam.readEach { kept.write(it.readByteArray(it.remaining())) }
                    got.complete(kept.toByteArray())
                }
            }) { server ->
                val client = connect(server.port)
                val (send, _) = client.open().getOrElse { fail("no stream was opened: $it") }
                body(send) { withTimeout(ValueSendTests.WAIT) { got.await() } }
                client.close()
            }
        }

    /** A stream whose peer reads everything as it arrives. */
    private fun withDrainedStream(body: suspend (QuicSendStream) -> Unit) =
        recordedBlocking {
            withCoreServer(realClock, onConnection = { core ->
                core.public().acceptEachStream {
                    ValueSendTests.receiveOf(this).seam.readEach { it.position(it.limit()) }
                }
            }) { server ->
                val client = connect(server.port)
                val (send, _) = client.open().getOrElse { fail("no stream was opened: $it") }
                body(send)
                client.close()
            }
        }

    /** A stream whose peer reads nothing until the test ends. */
    private fun withHeldStream(body: suspend (QuicSendStream) -> Unit) =
        recordedBlocking {
            val done = CompletableDeferred<Unit>()
            withCoreServer(realClock, onConnection = { core -> core.public().acceptEachStream { done.await() } }) { server ->
                val client = connect(server.port)
                val (send, _) = client.open().getOrElse { fail("no stream was opened: $it") }
                body(send)
                done.complete(Unit)
                client.close()
            }
        }

    private suspend fun connect(port: Int): QuicConnection = connectCore(realClock, port, loops = loops).connection.public()

    private companion object {
        const val SMALL = 48
        const val LARGE = 256 * 1_024
    }
}
