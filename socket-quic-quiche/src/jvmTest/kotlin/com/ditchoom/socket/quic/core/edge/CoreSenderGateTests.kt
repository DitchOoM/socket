package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.socket.quic.LentBuffer
import com.ditchoom.socket.quic.LentSend
import com.ditchoom.socket.quic.QuicConnection
import com.ditchoom.socket.quic.QuicReceiveStream
import com.ditchoom.socket.quic.QuicSendStream
import com.ditchoom.socket.quic.QuicStream
import com.ditchoom.socket.quic.ScopedRead
import com.ditchoom.socket.quic.SendEnd
import com.ditchoom.socket.quic.StreamOpen
import com.ditchoom.socket.quic.StreamRoom
import com.ditchoom.socket.quic.StreamSend
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.testing.testNetStack
import com.ditchoom.socket.quic.getOrElse
import com.ditchoom.socket.quic.network
import com.ditchoom.socket.quic.readEach
import com.ditchoom.socket.quic.trySend
import com.ditchoom.socket.testkit.flight.recordedBlocking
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

/**
 * A stream has one sender at a time, enforced: a sending call made while another holds the sender answers
 * [StreamSend.NotSent.SenderBusy] or [StreamWrite.NotWritten.SenderBusy] at once, sends nothing and leaves the other
 * call and the stream as they were. The first call is held inside its send by the peer's flow control: the server reads
 * nothing until the test lets it, and the payload is larger than the stream's window and send queue together, so the
 * holding call cannot return before then. The sender is given back on every way out: a return, a cancellation, a throw.
 */
class CoreSenderGateTests {
    private val loops = LoopSet(1, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aSendWhileAWriteWaitsForRoomIsRefusedAndSendsNothing() =
        recordedBlocking {
            val read = CompletableDeferred<Unit>()
            val received = Channel<ByteArray>(Channel.UNLIMITED)
            withCoreServer(onConnection = { core -> core.public().handleStreams { collect(it, read, received) } }) { server ->
                val client = connect(server.port)
                val (send, _) = client.openStream().orFail()
                val payload = payload()
                // Runs until its first suspension: the write took the sender and waits for room the peer does not make.
                val first = async(start = CoroutineStart.UNDISPATCHED) { send.write(bytes(payload), policy = WritePolicy.UntilClosed) }
                assertFalse(first.isCompleted, "a write larger than the window and the queue waits for the peer")

                val other = bytes(OTHER)
                assertSame<StreamSend>(StreamSend.NotSent.SenderBusy, send.trySend(other))
                assertSame<StreamSend>(StreamSend.NotSent.SenderBusy, send.trySend(other, SendEnd.Finish))
                assertSame<StreamSend>(StreamSend.NotSent.SenderBusy, send.tryFinish())
                assertSame<StreamWrite>(StreamWrite.NotWritten.SenderBusy, send.write(other))
                assertSame<StreamWrite>(StreamWrite.NotWritten.SenderBusy, send.write(other, SendEnd.Finish))
                assertSame<StreamWrite>(StreamWrite.NotWritten.SenderBusy, send.finish())
                assertEquals(OTHER.size, other.remaining(), "a refused send took nothing of its buffer")
                val lent = lentOf(send, OTHER)
                val busy = LentSend.NotSent(lent, StreamSend.NotSent.SenderBusy)
                assertEquals<LentSend>(busy, send.trySend(lent))
                assertEquals<LentSend>(busy, send.tryFinish(lent))
                assertEquals<LentSend>(busy, send.send(lent))
                assertEquals<LentSend>(busy, send.sendAndFinish(lent))
                assertEquals(OTHER.size, lent.bytes.remaining(), "a refused hand-over left the lent buffer the caller's, untouched")
                lent.bytes.freeIfNeeded()
                assertFalse(first.isCompleted, "the refusals left the waiting write alone")

                read.complete(Unit)
                assertSame<StreamWrite>(StreamWrite.Written, first.await())
                assertSame<StreamWrite>(StreamWrite.Written, send.finish(), "the sender is free once the write returned")
                assertSameBytes(payload, withTimeout(WAIT) { received.receive() })
                client.close()
            }
        }

    @Test
    fun aLentSendWaitingForRoomHoldsTheSender() =
        recordedBlocking {
            val read = CompletableDeferred<Unit>()
            val received = Channel<ByteArray>(Channel.UNLIMITED)
            withCoreServer(onConnection = { core -> core.public().handleStreams { collect(it, read, received) } }) { server ->
                val client = connect(server.port)
                val (send, _) = client.openStream().orFail()
                val payload = payload()
                val (waiting, at) = handedOverUntilOneWaits(send, payload)
                val other = bytes(OTHER)
                assertSame<StreamSend>(StreamSend.NotSent.SenderBusy, send.trySend(other))
                assertSame<StreamWrite>(StreamWrite.NotWritten.SenderBusy, send.write(other))
                assertSame<StreamWrite>(StreamWrite.NotWritten.SenderBusy, send.finish())
                assertEquals(OTHER.size, other.remaining())

                read.complete(Unit)
                assertSame<LentSend>(LentSend.Sent, waiting.await())
                assertSame<StreamWrite>(StreamWrite.Written, send.write(bytes(payload.copyOfRange(at, payload.size)), SendEnd.Finish))
                assertSameBytes(payload, withTimeout(WAIT) { received.receive() })
                client.close()
            }
        }

    @Test
    fun aWaitForRoomHoldsTheSender() =
        recordedBlocking {
            val read = CompletableDeferred<Unit>()
            val received = Channel<ByteArray>(Channel.UNLIMITED)
            withCoreServer(onConnection = { core -> core.public().handleStreams { collect(it, read, received) } }) { server ->
                val client = connect(server.port)
                val (send, _) = client.openStream().orFail()
                val payload = payload()
                val (full, room, at) = waiting(send, payload)
                val other = bytes(OTHER)
                assertSame<StreamSend>(StreamSend.NotSent.SenderBusy, send.trySend(other))
                assertSame<StreamWrite>(StreamWrite.NotWritten.SenderBusy, send.write(other))
                assertSame<StreamRoom>(StreamRoom.Room, full.awaitRoom(), "a second wait answers at once")
                assertEquals(OTHER.size, other.remaining())

                read.complete(Unit)
                assertSame<StreamRoom>(StreamRoom.Room, room.await())
                assertSame<StreamWrite>(StreamWrite.Written, send.write(bytes(payload.copyOfRange(at, payload.size)), SendEnd.Finish))
                assertSameBytes(payload, withTimeout(WAIT) { received.receive() })
                client.close()
            }
        }

    @Test
    fun aCancelledWriteGivesTheSenderBack() =
        recordedBlocking {
            val read = CompletableDeferred<Unit>()
            val unread = Channel<ByteArray>(Channel.UNLIMITED)
            withCoreServer(onConnection = { core -> core.public().handleStreams { collect(it, read, unread) } }) { server ->
                val client = connect(server.port)
                val (send, _) = client.openStream().orFail()
                val writer = launch(start = CoroutineStart.UNDISPATCHED) { send.write(bytes(payload()), policy = WritePolicy.UntilClosed) }
                assertSame<StreamSend>(StreamSend.NotSent.SenderBusy, send.trySend(bytes(OTHER)), "the write holds the sender")
                writer.cancelAndJoin()
                // The send is now answered for the queue's room, whatever it is, and not refused.
                when (val sent = send.trySend(bytes(OTHER))) {
                    StreamSend.Sent, is StreamSend.NotSent.WindowFull -> Unit
                    StreamSend.NotSent.SenderBusy, is StreamSend.NotSent.Over, is StreamSend.NotSent.TooLarge ->
                        fail("the cancelled write kept the sender: $sent")
                }
                read.complete(Unit)
                client.close()
            }
        }

    @Test
    fun aWriteThatThrowsFromTheCallersBufferGivesTheSenderBack() =
        recordedBlocking {
            val read = CompletableDeferred<Unit>().also { it.complete(Unit) }
            val received = Channel<ByteArray>(Channel.UNLIMITED)
            withCoreServer(onConnection = { core -> core.public().handleStreams { collect(it, read, received) } }) { server ->
                val client = connect(server.port)
                val (send, _) = client.openStream().orFail()
                assertFailsWith<CallerBufferFailed> { send.write(Throwing(bytes(OTHER))) }
                assertFailsWith<CallerBufferFailed> { send.trySend(Throwing(bytes(OTHER))) }
                assertSame<StreamWrite>(StreamWrite.Written, send.write(bytes(OTHER), SendEnd.Finish))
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
    ): Triple<StreamSend.NotSent.WindowFull, Deferred<StreamRoom>, Int> {
        var at = 0
        while (at < payload.size) {
            val until = minOf(at + SEND_PIECE, payload.size)
            when (val sent = send.trySend(bytes(payload.copyOfRange(at, until)))) {
                StreamSend.Sent -> at = until
                is StreamSend.NotSent.WindowFull -> {
                    val room = async(start = CoroutineStart.UNDISPATCHED) { sent.awaitRoom() }
                    if (!room.isCompleted) return Triple(sent, room, at)
                    assertSame<StreamRoom>(StreamRoom.Room, room.await())
                }
                StreamSend.NotSent.SenderBusy, is StreamSend.NotSent.Over, is StreamSend.NotSent.TooLarge ->
                    fail("the stream refused its one sender: $sent")
            }
        }
        fail("the whole payload fit the peer's window and the queue")
    }

    /** The server: holds each stream unread until [read], then reads it to its end and hands its bytes to [received]. */
    private suspend fun collect(
        incoming: com.ditchoom.socket.quic.QuicIncomingStream,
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
        val end = receive.readEach { chunk -> while (chunk.remaining() > 0) out.write(chunk.readByte().toInt()) }
        // A stream cut short sends nothing: the test that waits for its bytes then fails on its own timeout.
        if (end === ScopedRead.End.PeerFinished) received.send(out.toByteArray())
    }

    private suspend fun connect(port: Int): QuicConnection = connectCore(port, loops = loops).connection.public()

    private fun <S> StreamOpen<S>.orFail(): S = getOrElse { throw AssertionError("no stream was opened: $it") }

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

    /** Hands [payload] over in lent pieces until one waits for room, as the peer reads nothing; and how far that one reached. */
    private suspend fun CoroutineScope.handedOverUntilOneWaits(
        send: QuicSendStream,
        payload: ByteArray,
    ): Pair<Deferred<LentSend>, Int> {
        var at = 0
        while (at < payload.size) {
            val piece = lentOf(send, payload.copyOfRange(at, at + LENT_PIECE))
            at += LENT_PIECE
            val sent = async(start = CoroutineStart.UNDISPATCHED) { send.send(piece, WritePolicy.UntilClosed) }
            if (!sent.isCompleted) return sent to at
            assertSame<LentSend>(LentSend.Sent, sent.await())
        }
        fail("the whole payload fit the peer's window and the queue")
    }

    /** A buffer lent by [send], filled with [content] and ready to hand over. */
    private fun lentOf(
        send: QuicSendStream,
        content: ByteArray,
    ): LentBuffer =
        send.lend(content.size).also {
            it.bytes.writeBytes(content)
            it.bytes.resetForRead()
        }

    private fun bytes(content: ByteArray): PlatformBuffer =
        BufferFactory.network().allocate(content.size).apply {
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
        const val LENT_PIECE = 65_536
        const val SEND_PIECE = 16_384
        val OTHER = ByteArray(10) { 7 }
        val WAIT = 30.seconds
    }
}
