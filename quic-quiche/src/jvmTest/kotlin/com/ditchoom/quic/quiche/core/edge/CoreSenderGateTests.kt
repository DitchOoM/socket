package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.Deadline
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.Gone
import com.ditchoom.quic.NeverThis
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamRoom
import com.ditchoom.quic.StreamSend
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.readEach
import com.ditchoom.quic.trySend
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A stream has one sender at a time, enforced: a sending call made while another holds the sender answers
 * [NotNow.SenderBusy] or [NotNow.SenderBusy] at once, sends nothing and leaves the other
 * call and the stream as they were. The first call is held inside its send by the peer's flow control: the server reads
 * nothing until the test lets it, and the payload is larger than the stream's window and send queue together, so the
 * holding call cannot return before then. The sender is given back on every way out: a return, a cancellation, a throw.
 */
class CoreSenderGateTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aSendWhileAWriteWaitsForRoomIsRefusedAndSendsNothing() =
        recordedBlocking {
            val read = CompletableDeferred<Unit>()
            val received = Channel<ByteArray>(Channel.UNLIMITED)
            withCoreServer(realClock, onConnection = { core ->
                core.public().acceptEachStream { collect(this, read, received) }
            }) { server ->
                val client = connect(server.port)
                val (send, _) = client.open().orFail()
                val payload = payload()
                // Runs until its first suspension: the write took the sender and waits for room the peer does not make.
                val first =
                    async(start = CoroutineStart.UNDISPATCHED) { send.seam.writeAndFree(bytes(payload), policy = Deadline.UntilClosed) }
                assertFalse(first.isCompleted, "a write larger than the window and the queue waits for the peer")

                val other = bytes(OTHER)
                assertSame<StreamSend>(NotNow.SenderBusy, send.seam.tryWriteValue(other))
                assertSame<StreamSend>(NotNow.SenderBusy, send.seam.tryWriteValue(other, SendEnd.Finish))
                assertSame<StreamSend>(NotNow.SenderBusy, send.seam.tryWriteEnd())
                assertSame<StreamWrite>(NotNow.SenderBusy, send.seam.write(other))
                assertSame<StreamWrite>(NotNow.SenderBusy, send.seam.write(other, SendEnd.Finish))
                assertSame<StreamWrite>(NotNow.SenderBusy, send.seam.writeEnd())
                assertEquals(OTHER.size, other.remaining(), "a refused send took nothing of its buffer")
                assertFalse(first.isCompleted, "the refusals left the waiting write alone")

                read.complete(Unit)
                assertSame<StreamWrite>(StreamWrite.Written, first.await())
                assertSame<StreamWrite>(StreamWrite.Written, send.seam.writeEnd(), "the sender is free once the write returned")
                assertSameBytes(payload, withTimeout(WAIT) { received.receive() })
                client.close()
            }
        }

    @Test
    fun aWaitForRoomHoldsTheSender() =
        recordedBlocking {
            val read = CompletableDeferred<Unit>()
            val received = Channel<ByteArray>(Channel.UNLIMITED)
            withCoreServer(realClock, onConnection = { core ->
                core.public().acceptEachStream { collect(this, read, received) }
            }) { server ->
                val client = connect(server.port)
                val (send, _) = client.open().orFail()
                val payload = payload()
                val (full, room, at) = waiting(send, payload)
                val other = bytes(OTHER)
                assertSame<StreamSend>(NotNow.SenderBusy, send.seam.tryWriteValue(other))
                assertSame<StreamWrite>(NotNow.SenderBusy, send.seam.write(other))
                assertSame<StreamRoom>(StreamRoom.Room, full.awaitRoom(), "a second wait answers at once")
                assertEquals(OTHER.size, other.remaining())

                read.complete(Unit)
                assertSame<StreamRoom>(StreamRoom.Room, room.await())
                assertSame<StreamWrite>(
                    StreamWrite.Written,
                    send.seam.writeAndFree(bytes(payload.copyOfRange(at, payload.size)), SendEnd.Finish),
                )
                assertSameBytes(payload, withTimeout(WAIT) { received.receive() })
                client.close()
            }
        }

    @Test
    fun aCancelledWriteGivesTheSenderBack() =
        recordedBlocking {
            val read = CompletableDeferred<Unit>()
            val unread = Channel<ByteArray>(Channel.UNLIMITED)
            withCoreServer(realClock, onConnection = { core -> core.public().acceptEachStream { collect(this, read, unread) } }) { server ->
                val client = connect(server.port)
                val (send, _) = client.open().orFail()
                val writer =
                    launch(start = CoroutineStart.UNDISPATCHED) { send.seam.writeAndFree(bytes(payload()), policy = Deadline.UntilClosed) }
                assertSame<StreamSend>(NotNow.SenderBusy, send.seam.tryWriteValue(bytes(OTHER)), "the write holds the sender")
                writer.cancelAndJoin()
                // The send is now answered for the queue's room, whatever it is, and not refused.
                when (val sent = send.seam.tryWriteValue(bytes(OTHER))) {
                    StreamSend.Queued, is NotNow.WindowFull -> Unit
                    NotNow.SenderBusy, is Gone.Over, is NeverThis.TooLarge ->
                        fail("the cancelled write kept the sender: $sent")
                }
                read.complete(Unit)
                client.close()
            }
        }

    /**
     * The message rule on a stream write: a caller cancelled while its write waits for room, with part of the message already
     * queued, does not leave half of it. The rest is queued past the bound, the stream is not reset, and the peer reads the whole
     * message and then the next write, byte for byte. The order is forced: the write holds the sender, waiting on a peer that
     * reads nothing; it is cancelled; only then does the peer read.
     */
    @Test
    fun aWriteCancelledWithPartQueuedFinishesItsMessageAndTheStreamGoesOn() =
        recordedBlocking {
            val read = CompletableDeferred<Unit>()
            val received = Channel<ByteArray>(Channel.UNLIMITED)
            withCoreServer(realClock, onConnection = { core ->
                core.public().acceptEachStream { collect(this, read, received) }
            }) { server ->
                val client = connect(server.port)
                val (send, _) = client.open().orFail()
                val payload = payload()
                val writer =
                    launch(start = CoroutineStart.UNDISPATCHED) { send.seam.writeAndFree(bytes(payload), policy = Deadline.UntilClosed) }
                assertSame<StreamSend>(NotNow.SenderBusy, send.seam.tryWriteValue(bytes(OTHER)), "the write holds the sender, part queued")
                writer.cancelAndJoin()
                read.complete(Unit)
                assertSame<StreamWrite>(
                    StreamWrite.Written,
                    send.seam.writeAndFree(bytes(OTHER), SendEnd.Finish),
                    "the stream is not reset: the next write goes on after the cancelled one",
                )
                assertSameBytes(payload + OTHER, withTimeout(WAIT) { received.receive() })
                client.close()
            }
        }

    /**
     * The same for a write that also ends our side: cancelled with part of its message queued, the rest is queued and the FIN behind
     * it, so the peer reads the whole message and its end with nothing more from the caller; our side is over for the next write.
     */
    @Test
    fun aFinishingWriteCancelledWithPartQueuedStillEndsOurSideBehindItsWholeMessage() =
        recordedBlocking {
            val read = CompletableDeferred<Unit>()
            val received = Channel<ByteArray>(Channel.UNLIMITED)
            withCoreServer(realClock, onConnection = { core ->
                core.public().acceptEachStream { collect(this, read, received) }
            }) { server ->
                val client = connect(server.port)
                val (send, _) = client.open().orFail()
                val payload = payload()
                val writer =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        send.seam.writeAndFree(bytes(payload), SendEnd.Finish, Deadline.UntilClosed)
                    }
                assertSame<StreamSend>(NotNow.SenderBusy, send.seam.tryWriteValue(bytes(OTHER)), "the write holds the sender, part queued")
                writer.cancelAndJoin()
                read.complete(Unit)
                assertSameBytes(payload, withTimeout(WAIT) { received.receive() })
                assertSame<StreamWrite>(Gone.Finished, send.seam.writeAndFree(bytes(OTHER)), "our side ended with the cancelled write")
                client.close()
            }
        }

    @Test
    fun aWriteThatThrowsFromTheCallersBufferGivesTheSenderBack() =
        recordedBlocking {
            val read = CompletableDeferred<Unit>().also { it.complete(Unit) }
            val received = Channel<ByteArray>(Channel.UNLIMITED)
            withCoreServer(realClock, onConnection = { core ->
                core.public().acceptEachStream { collect(this, read, received) }
            }) { server ->
                val client = connect(server.port)
                val (send, _) = client.open().orFail()
                assertFailsWith<CallerBufferFailed> { send.seam.write(Throwing(bytes(OTHER))) }
                assertFailsWith<CallerBufferFailed> { send.seam.tryWriteValue(Throwing(bytes(OTHER))) }
                assertSame<StreamWrite>(StreamWrite.Written, send.seam.writeAndFree(bytes(OTHER), SendEnd.Finish))
                assertSameBytes(OTHER, withTimeout(WAIT) { received.receive() })
                client.close()
            }
        }

    /**
     * Sends [payload] in pieces with [QuicSendStream.trySend] and waits for room, until a wait suspends: the peer's window
     * is spent, so it waits on. Its wait runs until its first suspension; any resume of it is dispatched to this test's one
     * thread, which runs nothing else until the test suspends, so the wait holds the sender until then. Answers the wait
     * and how far into [payload] the queue took.
     */
    private suspend fun CoroutineScope.waiting(
        send: QuicSendStream,
        payload: ByteArray,
    ): Triple<NotNow.WindowFull, Deferred<StreamRoom>, Int> {
        var at = 0
        while (at < payload.size) {
            val until = minOf(at + SEND_PIECE, payload.size)
            when (val sent = send.seam.tryWriteValue(bytes(payload.copyOfRange(at, until)))) {
                StreamSend.Queued -> at = until
                is NotNow.WindowFull -> {
                    val room = async(start = CoroutineStart.UNDISPATCHED) { sent.awaitRoom() }
                    if (!room.isCompleted) return Triple(sent, room, at)
                    assertSame<StreamRoom>(StreamRoom.Room, room.await())
                }
                NotNow.SenderBusy, is Gone.Over, is NeverThis.TooLarge ->
                    fail("the stream refused its one sender: $sent")
            }
        }
        fail("the whole payload fit the peer's window and the queue")
    }

    /** The server: holds each stream unread until [read], then reads it to its end and hands its bytes to [received]. */
    private suspend fun collect(
        incoming: com.ditchoom.quic.QuicIncomingStream,
        read: CompletableDeferred<Unit>,
        received: Channel<ByteArray>,
    ) {
        val receive: QuicReceiveStream =
            when (incoming) {
                is QuicStream -> incoming.receive
                is QuicReceiveStream -> incoming
            }
        read.await()
        val out = java.io.ByteArrayOutputStream()
        val end = receive.seam.readEach { chunk -> while (chunk.remaining() > 0) out.write(chunk.readByte().toInt()) }
        // A stream cut short sends nothing: the test that waits for its bytes then fails on its own timeout.
        if (end === ScopedRead.End.PeerFinished) received.send(out.toByteArray())
    }

    private suspend fun connect(port: Int): QuicConnection = connectCore(realClock, port, loops = loops).connection.public()

    private fun <S> Outcome<S, StreamNotOpened>.orFail(): S = getOrElse { throw AssertionError("no stream was opened: $it") }

    private fun assertSameBytes(
        expected: ByteArray,
        actual: ByteArray,
    ) {
        val firstDiffering = (0 until minOf(expected.size, actual.size)).firstOrNull { expected[it] != actual[it] }
        assertTrue(
            expected.size == actual.size && firstDiffering == null,
            "expected ${expected.size} B, got ${actual.size} B, first differing index ${firstDiffering ?: "none"}",
        )
    }

    private fun bytes(content: ByteArray): PlatformBuffer =
        BufferFactory.Default.allocate(content.size.bytes).apply {
            writeBytes(content)
            resetForRead()
        }

    /** Larger than the server's stream window and the client's send queue together. */
    private fun payload() = ByteArray(PAYLOAD) { (it * 31 + it / 251).toByte() }

    /** A caller's buffer that fails as it is read. */
    private class Throwing(
        inner: ReadBuffer,
    ) : ReadBuffer by inner {
        override fun remaining(): Int = throw CallerBufferFailed()

        override fun limit(): Int = throw CallerBufferFailed()
    }

    private class CallerBufferFailed : RuntimeException()

    private companion object {
        const val PAYLOAD = 4 * 1_048_576
        val OTHER = ByteArray(10) { 7 }
        val WAIT = 30.seconds
        const val SEND_PIECE = 16_384
    }
}
