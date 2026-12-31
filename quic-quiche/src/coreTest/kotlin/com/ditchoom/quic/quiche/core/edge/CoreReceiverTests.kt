package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.Gone
import com.ditchoom.quic.NeverThis
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamClosedException
import com.ditchoom.quic.QuicStreamReceiver
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamReceive
import com.ditchoom.quic.StreamSend
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.readEach
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A stream's receiver, called without suspension on the connection's handler lane, and the non-suspending send it
 * replies with, over a real loopback socket on every platform.
 */
class CoreReceiverTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aReceiverGetsEveryByteInOrderThenTheEnd() =
        recordedBlocking {
            val echoed = CountingEcho()
            withCoreServer(realClock, onConnection = { core -> core.public().acceptEachStream(echoed::echo) }) { server ->
                val client = connect(server.port)
                val (send, receive) = client.open().orFail()
                val collected = Collected()
                assertSame(StreamReceive.Receiving, receive.receive(collected))
                assertIs<StreamWrite.Written>(send.seam.writeAndFree(bytes(big()), SendEnd.Finish))
                assertSame<End>(End.PeerFinished, withTimeout(WAIT) { collected.end.await() })
                assertSameBytes(big(), collected.bytes()) { "server ${echoed.describe()}; client receiver ${collected.describe()}" }
                client.close()
            }
        }

    @Test
    fun aReceiverRepliesWithTrySendWithoutSuspending() =
        recordedBlocking {
            val refused = CompletableDeferred<StreamSend>()
            withCoreServer(realClock, onConnection = { core ->
                core.public().acceptEachStream {
                    val stream = this as QuicStream
                    val ended = CompletableDeferred<End>()
                    val echo =
                        object : QuicStreamReceiver {
                            override fun onBytes(bytes: ReadBuffer) {
                                when (val sent = stream.send.seam.tryWriteValue(bytes)) {
                                    is StreamSend.Queued -> bytes.position(bytes.limit())
                                    else -> refused.complete(sent)
                                }
                            }

                            override fun onEnd(end: End) {
                                stream.send.seam.tryWriteEnd()
                                ended.complete(end)
                            }
                        }
                    stream.receive.receive(echo)
                    ended.await()
                }
            }) { server ->
                val client = connect(server.port)
                val (send, receive) = client.open().orFail()
                repeat(ROUNDS) { round ->
                    val message = ByteArray(MESSAGE) { (it + round).toByte() }
                    assertIs<StreamWrite.Written>(send.seam.writeAndFree(bytes(message)))
                    val got = Collected.read(receive, MESSAGE)
                    assertContentEquals(message, got, "round $round")
                }
                assertIs<StreamWrite.Written>(send.seam.writeEnd())
                assertSame<ScopedRead.NoData>(ScopedRead.End.PeerFinished, withTimeout(WAIT) { receive.seam.readEach { } })
                assertEquals(false, refused.isCompleted, "every reply fit: ${if (refused.isCompleted) refused.await() else ""}")
                client.close()
            }
        }

    @Test
    fun aReplyTheFullSendQueueRefusesIsOfferedAgainWholeAndArrivesWhole() =
        recordedBlocking {
            val left = CompletableDeferred<Unit>()
            withCoreServer(realClock, onConnection = { core ->
                core.public().acceptEachStream {
                    val stream = this as QuicStream
                    val ended = CompletableDeferred<End>()
                    // The reply is the bytes themselves: trySend takes all of them or none, and the receiver reads them
                    // only when taken, so a call refused for want of room is offered again once the queue made room.
                    val echo =
                        object : QuicStreamReceiver {
                            override fun onBytes(bytes: ReadBuffer) {
                                when (stream.send.seam.tryWriteValue(bytes)) {
                                    StreamSend.Queued -> bytes.position(bytes.limit())
                                    else -> left.complete(Unit)
                                }
                            }

                            override fun onEnd(end: End) {
                                stream.send.seam.tryWriteEnd()
                                ended.complete(end)
                            }
                        }
                    stream.receive.receive(echo)
                    ended.await()
                }
            }) { server ->
                val client = connect(server.port)
                val (send, receive) = client.open().orFail()
                coroutineScope {
                    launch {
                        val chunk = BufferFactory.deterministic().allocate(LARGE_CHUNK.bytes)
                        var at = 0
                        while (at < LARGE) {
                            chunk.resetForWrite()
                            repeat(LARGE_CHUNK) { chunk.writeByte(((at + it) % PATTERN).toByte()) }
                            chunk.resetForRead()
                            assertIs<StreamWrite.Written>(send.seam.write(chunk))
                            at += LARGE_CHUNK
                        }
                        assertIs<StreamWrite.Written>(send.seam.writeEnd())
                    }
                    // Unread, the reply fills this stream's window and then the server's send queue: the receiver must
                    // leave a call's bytes for the next before anything is read.
                    try {
                        withTimeout(LONG_WAIT) { left.await() }
                    } catch (_: TimeoutCancellationException) {
                        fail("the receiver never left a call's bytes for the next")
                    }
                    var got = 0
                    val end =
                        withTimeout(LONG_WAIT) {
                            receive.seam.readEach { bytes ->
                                while (bytes.remaining() > 0) {
                                    assertEquals((got % PATTERN).toByte(), bytes.readByte(), "byte $got")
                                    got++
                                }
                            }
                        }
                    assertSame<ScopedRead.NoData>(ScopedRead.End.PeerFinished, end)
                    assertEquals(LARGE, got)
                }
                client.close()
            }
        }

    /**
     * The send queue makes room while the receiver is still in the call that could not reply: the room is not lost.
     * The receiver stays in that call until the client has every byte it queued, so every room the loop made for it
     * was made during the call, and none comes after. The call is offered a whole buffer, so no new bytes can be
     * read in after it to wake the stream either.
     */
    @OptIn(ExperimentalAtomicApi::class)
    @Test
    fun roomMadeDuringACallThatTookNothingOffersTheHeldBytesAgain() =
        recordedBlocking {
            val refused = CompletableDeferred<Unit>()
            val queued = AtomicLong(0L)
            val got = AtomicLong(0L)
            val heldTooLong = CompletableDeferred<Long>()
            withCoreServer(realClock, onConnection = { core ->
                core.public().acceptEachStream {
                    val stream = this as QuicStream
                    val ended = CompletableDeferred<End>()
                    val echo =
                        object : QuicStreamReceiver {
                            override fun onBytes(bytes: ReadBuffer) {
                                val offered = bytes.remaining()
                                val taken = if (stream.send.seam.tryWriteValue(bytes) === StreamSend.Queued) offered else 0
                                bytes.position(bytes.position() + taken)
                                queued.addAndFetch(taken.toLong())
                                if (taken > 0 || offered < WHOLE_CALL || refused.isCompleted) return
                                refused.complete(Unit)
                                val until = TimeSource.Monotonic.markNow() + LONG_WAIT
                                while (got.load() < queued.load()) {
                                    if (until.hasPassedNow()) {
                                        heldTooLong.complete(got.load())
                                        return
                                    }
                                }
                            }

                            override fun onEnd(end: End) {
                                stream.send.seam.tryWriteEnd()
                                ended.complete(end)
                            }
                        }
                    stream.receive.receive(echo)
                    ended.await()
                }
            }) { server ->
                val client = connect(server.port)
                val (send, receive) = client.open().orFail()
                coroutineScope {
                    launch {
                        val chunk = BufferFactory.deterministic().allocate(LARGE_CHUNK.bytes)
                        var at = 0
                        while (at < LARGE) {
                            chunk.resetForWrite()
                            repeat(LARGE_CHUNK) { chunk.writeByte(((at + it) % PATTERN).toByte()) }
                            chunk.resetForRead()
                            assertIs<StreamWrite.Written>(send.seam.write(chunk))
                            at += LARGE_CHUNK
                        }
                        assertIs<StreamWrite.Written>(send.seam.writeEnd())
                    }
                    // Unread, the reply fills this stream's window and then the server's send queue, so a call takes nothing.
                    try {
                        withTimeout(LONG_WAIT) { refused.await() }
                    } catch (_: TimeoutCancellationException) {
                        fail("no call found the send queue full")
                    }
                    val end =
                        withTimeout(LONG_WAIT) {
                            receive.seam.readEach { bytes ->
                                // Plain locals and no message per byte: a slow emulator took 0.3 s a call, past the write's deadline.
                                val from = got.load()
                                val length = bytes.remaining()
                                for (i in 0 until length) {
                                    val byte = bytes.readByte()
                                    if (byte != ((from + i) % PATTERN).toByte()) fail("byte ${from + i} is $byte")
                                }
                                got.addAndFetch(length.toLong())
                            }
                        }
                    assertEquals(false, heldTooLong.isCompleted, "the client never got what the server queued")
                    assertSame<ScopedRead.NoData>(ScopedRead.End.PeerFinished, end)
                    assertEquals(LARGE.toLong(), got.load())
                }
                client.close()
            }
        }

    @Test
    fun aStreamHasOneReaderAReceiverOrReads() =
        recordedBlocking {
            withCoreServer(realClock, onConnection = { core -> core.public().acceptEachStream(::echo) }) { server ->
                val client = connect(server.port)
                val (send, receive) = client.open().orFail()
                val collected = Collected()
                assertSame(StreamReceive.Receiving, receive.receive(collected))
                assertSame(StreamReceive.NotReceiving.AlreadyReading, receive.receive(Collected()))
                assertFailsWith<QuicStreamClosedException> { receive.seam.readEach { } }
                send.closeWrite()
                withTimeout(WAIT) { collected.end.await() }
                client.close()
            }
        }

    @Test
    fun aReceiverHearsTheConnectionsEnd() =
        recordedBlocking {
            withCoreServer(realClock, onConnection = { core ->
                val connection = core.public()
                connection.acceptEachStream { connection.abort(QuicAppErrorCode(CLOSE_CODE)) }
            }) { server ->
                val client = connect(server.port)
                val (send, receive) = client.open().orFail()
                val collected = Collected()
                receive.receive(collected)
                send.seam.writeAndFree(bytes(ByteArray(MESSAGE)))
                val end = assertIs<End.PeerClosed>(withTimeout(WAIT) { collected.end.await() })
                assertIs<com.ditchoom.quic.QuicAppErrorCode>(end.code)
                assertIs<Gone.ConnectionEnded>(send.seam.tryWriteValue(bytes(ByteArray(MESSAGE))))
            }
        }

    @Test
    fun aSendThePeerStoppedEndsAsAValue() =
        recordedBlocking {
            withCoreServer(realClock, onConnection = { core ->
                core.public().acceptEachStream {
                    val stream = this as QuicStream
                    stream.receive.stop(QuicAppErrorCode(STOP_CODE))
                    stream.send.closeWrite()
                }
            }) { server ->
                val client = connect(server.port)
                val (send, _) = client.open().orFail()
                val chunk = ByteArray(MESSAGE)
                val stopped =
                    withTimeout(WAIT) {
                        while (true) {
                            when (val sent = send.seam.tryWriteValue(bytes(chunk))) {
                                is StreamSend.Queued -> kotlinx.coroutines.delay(10)
                                is NotNow.WindowFull ->
                                    when (val room = sent.awaitRoom()) {
                                        is Gone.Over -> return@withTimeout room
                                        else -> Unit
                                    }
                                NotNow.SenderBusy -> fail("this stream has one sender, yet another call was sending")
                                is NeverThis.TooLarge -> fail("bytes sent as they come are never one value too large: $sent")
                                is Gone.Over -> return@withTimeout sent
                            }
                        }
                        @Suppress("UNREACHABLE_CODE")
                        Gone.Finished
                    }
                assertEquals(STOP_CODE, assertIs<Gone.PeerStopped>(stopped).code.value)
                assertSame(stopped, send.seam.tryWriteValue(bytes(chunk)), "the first failure stays")
                client.close()
            }
        }

    private suspend fun connect(port: Int): QuicConnection = connectCore(realClock, port, loops = loops).connection.public()

    private fun <S> Outcome<S, StreamNotOpened>.orFail(): S = getOrElse { throw AssertionError("no stream was opened: $it") }

    private suspend fun echo(incoming: QuicIncomingStream) {
        when (incoming) {
            is QuicStream -> incoming.receive.seam.readEach { incoming.send.seam.write(it) }
            is QuicReceiveStream -> incoming.seam.readEach { }
        }
    }

    /** Fails with the sizes, the first differing index and [why] instead of both arrays, which overflow a test report. */
    private fun assertSameBytes(
        expected: ByteArray,
        actual: ByteArray,
        why: () -> String,
    ) {
        val firstDiffering = (0 until minOf(expected.size, actual.size)).firstOrNull { expected[it] != actual[it] }
        if (expected.size != actual.size || firstDiffering != null) {
            fail("expected ${expected.size} B, got ${actual.size} B, first differing index ${firstDiffering ?: "none"}: ${why()}")
        }
    }

    /** The server's echo, counting what it read and what its writes took. */
    @OptIn(ExperimentalAtomicApi::class)
    private class CountingEcho {
        private val read = AtomicLong(0L)
        private val written = AtomicLong(0L)
        private val notWritten = AtomicInt(0)

        suspend fun echo(incoming: QuicIncomingStream) {
            when (incoming) {
                is QuicStream ->
                    incoming.receive.seam.readEach { chunk ->
                        val length = chunk.remaining().toLong()
                        read.addAndFetch(length)
                        when (incoming.send.seam.write(chunk)) {
                            is StreamWrite.Written -> written.addAndFetch(length)
                            else -> notWritten.addAndFetch(1)
                        }
                    }
                is QuicReceiveStream -> incoming.seam.readEach { }
            }
        }

        fun describe(): String = "read=${read.load()} B written=${written.load()} B writesNotWritten=${notWritten.load()}"
    }

    /**
     * A receiver that keeps a copy of everything it is lent, and completes [end] with the end. It counts its calls, the
     * bytes it was lent and the most calls it saw at once, which the contract says is one.
     */
    @OptIn(ExperimentalAtomicApi::class)
    private class Collected : QuicStreamReceiver {
        private val got = ArrayList<Byte>()
        val end = CompletableDeferred<End>()
        private val inside = AtomicInt(0)
        private val mostInside = AtomicInt(0)
        private val calls = AtomicInt(0)
        private val lent = AtomicLong(0L)

        override fun onBytes(bytes: ReadBuffer) {
            val now = inside.addAndFetch(1)
            while (true) {
                val most = mostInside.load()
                if (now <= most || mostInside.compareAndSet(most, now)) break
            }
            calls.addAndFetch(1)
            lent.addAndFetch(bytes.remaining().toLong())
            while (bytes.remaining() > 0) got.add(bytes.readByte())
            inside.addAndFetch(-1)
        }

        fun describe(): String = "calls=${calls.load()} lent=${lent.load()} B kept=${got.size} B mostAtOnce=${mostInside.load()}"

        override fun onEnd(end: End) {
            this.end.complete(end)
        }

        fun bytes(): ByteArray = got.toByteArray()

        companion object {
            /** Reads [length] bytes with suspend reads. */
            suspend fun read(
                receive: QuicReceiveStream,
                length: Int,
            ): ByteArray {
                val out = ArrayList<Byte>()
                while (out.size < length) {
                    receive
                        .seam
                        .read { while (it.remaining() > 0) out.add(it.readByte()) }
                        .getOrElse { throw AssertionError("the echo ended after ${out.size} B: $it") }
                }
                return out.toByteArray()
            }
        }
    }

    private fun bytes(content: ByteArray): ReadBuffer =
        BufferFactory.deterministic().allocate(content.size.bytes).apply {
            writeBytes(content)
            resetForRead()
        }

    private fun big() = ByteArray(BIG) { (it * 31).toByte() }

    private companion object {
        const val BIG = 1_048_576
        const val MESSAGE = 1_000
        const val LARGE = 4 * 1_048_576
        const val LARGE_CHUNK = 16_384

        // What one call is lent at most: the stream inbox's buffer.
        const val WHOLE_CALL = 65_536
        const val PATTERN = 251
        const val ROUNDS = 100
        const val STOP_CODE = 0x42L
        const val CLOSE_CODE = 0x77L
        val WAIT = 10.seconds
        val LONG_WAIT = 60.seconds
    }
}
