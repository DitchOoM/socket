package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.End
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamReceiver
import com.ditchoom.quic.ReadAtLeast
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.StreamReceive
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.readKeeping
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * The read that keeps what its block leaves: the kept bytes are the start of what the stream's next reader is shown,
 * a read waits for as many bytes as it needs in one piece, and the stream's end is answered once nothing is kept, on
 * every platform. The server sends what each test cues, so a test decides what has arrived when it reads.
 */
class CoreKeepingReadTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun whatABlockLeavesIsTheStartOfTheNextRead() =
        scripted { cue, receive ->
            cue.send(Send.Bytes(0, 10))
            assertContentEquals(count(0, 4), receive.keeping(ReadAtLeast.of(10.bytes)) { it.take(4) })
            assertContentEquals(count(4, 10), receive.keeping { it.takeAll() })
        }

    @Test
    fun aReadThatTakesNothingLosesNothing() =
        scripted { cue, receive ->
            cue.send(Send.Bytes(0, 10))
            assertEquals(10, receive.keeping(ReadAtLeast.of(10.bytes)) { it.remaining() })
            assertEquals(10, receive.keeping { it.remaining() })
            assertContentEquals(count(0, 10), receive.keeping { it.takeAll() })
        }

    @Test
    fun aReadThatNeedsMoreWaitsForThemAndIsShownTheKeptBytesFirst() =
        scripted { cue, receive ->
            cue.send(Send.Bytes(0, 3))
            assertEquals(3, receive.keeping(ReadAtLeast.of(3.bytes)) { it.remaining() })
            // Nothing more was sent: the kept bytes alone do not run the block, and the passed deadline keeps them.
            assertSame<Any>(
                ScopedRead.DeadlinePassed,
                receive
                    .seam
                    .readKeeping(
                        Deadline.Within(SHORT),
                        ReadAtLeast.moreThan(3),
                    ) { fail("only the kept bytes") }
                    .fold({ it }, { it }),
            )
            cue.send(Send.Bytes(3, 5))
            assertContentEquals(count(0, 5), receive.keeping(ReadAtLeast.moreThan(3)) { it.takeAll() })
        }

    @Test
    fun aReadIsShownAFrameInOnePieceHoweverItArrives() =
        scripted { cue, receive ->
            repeat(FRAME / PIECE) { cue.send(Send.Bytes(it * PIECE, (it + 1) * PIECE)) }
            assertContentEquals(count(0, FRAME), receive.keeping(ReadAtLeast.of(FRAME.bytes)) { it.takeAll() })
        }

    @Test
    fun framesParsedInPlaceAcrossManyReadsLoseNothing() =
        scripted { cue, receive ->
            val frames = (0 until FRAMES).map { 1 + (it * 7_919) % MAX_FRAME }
            cue.send(Send.Frames(frames))
            cue.send(Send.Finish)
            var parsed = 0
            var need = ReadAtLeast.Any
            var end: ScopedRead.NoData = ScopedRead.DeadlinePassed
            while (parsed < FRAMES) {
                receive
                    .seam
                    .readKeeping(atLeast = need) { lent ->
                        need = ReadAtLeast.moreThan(lent.remaining())
                        while (lent.remaining() >= HEADER) {
                            val at = lent.position()
                            val length = lent.readShort().toInt() and 0xFFFF
                            if (lent.remaining() < length) {
                                lent.position(at)
                                need = ReadAtLeast.of((HEADER + length).bytes)
                                break
                            }
                            assertEquals(frames[parsed], length, "frame $parsed")
                            repeat(length) { assertEquals((parsed + it).toByte(), lent.readByte(), "frame $parsed byte $it") }
                            parsed++
                            need = ReadAtLeast.moreThan(lent.remaining())
                        }
                    }.getOrElse { throw AssertionError("the stream ended after $parsed frames: $it") }
            }
            end = receive.seam.readKeeping { fail("bytes after the last frame: ${it.remaining()}") }.fold({ end }, { it })
            assertSame(ScopedRead.End.PeerFinished, end)
        }

    @Test
    fun theEndIsAnsweredOnceNoBytesAreKept() =
        scripted { cue, receive ->
            cue.send(Send.Bytes(0, 6))
            cue.send(Send.Finish)
            assertContentEquals(count(0, 2), receive.keeping(ReadAtLeast.of(6.bytes)) { it.take(2) })
            // Four are kept and no more will come: a read that needs five is told so, which is not the end, and the four stay.
            assertEquals<Any>(
                ScopedRead.EndedShort(ScopedRead.End.PeerFinished),
                receive.seam.readKeeping(atLeast = ReadAtLeast.of(5.bytes)) { fail("fewer than it needs") }.fold({ it }, { it }),
            )
            assertContentEquals(count(2, 3), receive.keeping { it.take(1) })
            assertContentEquals(count(3, 6), receive.keeping { it.takeAll() })
            repeat(2) {
                assertSame<Any>(ScopedRead.End.PeerFinished, receive.seam.readKeeping { fail("bytes after the end") }.fold({ it }, { it }))
            }
        }

    @Test
    fun aReadThatDropsIsShownTheKeptBytesToo() =
        scripted { cue, receive ->
            cue.send(Send.Bytes(0, 10))
            assertContentEquals(count(0, 4), receive.keeping(ReadAtLeast.of(10.bytes)) { it.take(4) })
            assertContentEquals(count(4, 6), receive.seam.read { it.take(2) }.getOrElse { throw AssertionError("no bytes: $it") })
            cue.send(Send.Bytes(10, 12))
            // The dropping read left four; they are gone, and the next bytes are the ones sent after.
            assertContentEquals(count(10, 12), receive.keeping(ReadAtLeast.of(2.bytes)) { it.takeAll() })
        }

    @Test
    fun keptBytesGoFirstToAReceiverRegisteredAfter() =
        scripted { cue, receive ->
            cue.send(Send.Bytes(0, 10))
            assertContentEquals(count(0, 3), receive.keeping(ReadAtLeast.of(10.bytes)) { it.take(3) })
            val rest = Collect()
            assertSame(StreamReceive.Receiving, receive.receive(rest))
            cue.send(Send.Bytes(10, 15))
            cue.send(Send.Finish)
            assertSame<End>(End.PeerFinished, withTimeout(WAIT) { rest.end.await() })
            assertContentEquals(count(3, 15), rest.bytes())
        }

    @Test
    fun bytesKeptOfAFinishedStreamGoToAReceiverWithItsEnd() =
        scripted { cue, receive ->
            cue.send(Send.Bytes(0, 10))
            cue.send(Send.Finish)
            assertContentEquals(count(0, 3), receive.keeping(ReadAtLeast.of(10.bytes)) { it.take(3) })
            // The read that needs more than the stream will have meets its end, so the receiver comes after the FIN was read.
            assertEquals<Any>(
                ScopedRead.EndedShort(ScopedRead.End.PeerFinished),
                receive.seam.readKeeping(atLeast = ReadAtLeast.of(8.bytes)) { fail("fewer than it needs") }.fold({ it }, { it }),
            )
            val rest = Collect()
            assertSame(StreamReceive.Receiving, receive.receive(rest))
            assertSame<End>(End.PeerFinished, withTimeout(WAIT) { rest.end.await() })
            assertContentEquals(count(3, 10), rest.bytes())
        }

    @Test
    fun aReceiverIsRefusedWhileABlockHasTheBytesAndTheyStayKept() =
        scripted { cue, receive ->
            cue.send(Send.Bytes(0, 10))
            val refused =
                receive
                    .seam
                    .readKeeping(atLeast = ReadAtLeast.of(10.bytes)) {
                        it.take(3)
                        receive.receive(Collect())
                    }.getOrElse { throw AssertionError("no bytes: $it") }
            assertSame<StreamReceive>(StreamReceive.NotReceiving.AlreadyReading, refused)
            assertContentEquals(count(3, 10), receive.keeping { it.takeAll() })
        }

    @Test
    fun bytesKeptWhenTheConnectionEndsAreReadAfterIt() =
        scripted { cue, receive, client ->
            cue.send(Send.Bytes(0, 15))
            assertContentEquals(count(0, 3), receive.keeping(ReadAtLeast.of(15.bytes)) { it.take(3) })
            cue.send(Send.Close)
            withTimeout(WAIT) { client.state.first { it is ConnectionPhase.Closed } }
            // Twelve are kept: a read that needs more is told the connection ended, and they stay.
            val unmet = receive.seam.readKeeping(atLeast = ReadAtLeast.of(13.bytes)) { fail("fewer than it needs") }.fold({ it }, { it })
            assertIs<ScopedRead.End.ConnectionEnded>(assertIs<ScopedRead.EndedShort>(unmet).end)
            assertContentEquals(count(3, 5), receive.seam.readKeeping { it.take(2) }.getOrElse { fail("the kept bytes are gone: $it") })
            assertContentEquals(count(5, 15), receive.seam.readKeeping { it.takeAll() }.getOrElse { fail("the rest is gone: $it") })
            assertIs<ScopedRead.End.ConnectionEnded>(receive.seam.readKeeping { fail("bytes after the end") }.fold({ it }, { it }))
        }

    @Test
    fun whatABlockLeavesAfterTheConnectionEndedUnderItIsReadNext() =
        scripted { cue, receive, client ->
            cue.send(Send.Bytes(0, 15))
            val taken =
                receive.keeping(ReadAtLeast.of(15.bytes)) {
                    cue.send(Send.Close)
                    withTimeout(WAIT) { client.state.first { state -> state is ConnectionPhase.Closed } }
                    it.take(3)
                }
            assertContentEquals(count(0, 3), taken)
            assertContentEquals(count(3, 15), receive.keeping { it.takeAll() })
            assertIs<ScopedRead.End.ConnectionEnded>(receive.seam.readKeeping { fail("bytes after the end") }.fold({ it }, { it }))
        }

    @Test
    fun aStreamsBufferHasRoomForTheMostAReadCanNeed() {
        assertTrue(
            LentBytes.ROOM.bytes >= ReadAtLeast.MAX_BYTES,
            "a read may need ${ReadAtLeast.MAX_BYTES} B of a ${LentBytes.ROOM} B buffer",
        )
    }

    /** What the server does next on the one stream the client opened. */
    private sealed interface Send {
        /** Writes the bytes [from] until [until], each its own index. */
        class Bytes(
            val from: Int,
            val until: Int,
        ) : Send

        /** Writes a frame per length: two bytes of length, then that many bytes counting up from the frame's index. */
        class Frames(
            val lengths: List<Int>,
        ) : Send

        data object Finish : Send

        /** Closes the connection. */
        data object Close : Send
    }

    /** Connects, opens a stream the server answers as [cue] says, and runs [body] on its receiving side. */
    private fun scripted(body: suspend (Channel<Send>, QuicReceiveStream) -> Unit) = scripted { cue, receive, _ -> body(cue, receive) }

    private fun scripted(body: suspend (Channel<Send>, QuicReceiveStream, CoreConnection) -> Unit) =
        recordedBlocking {
            val cue = Channel<Send>(Channel.UNLIMITED)
            withCoreServer(realClock, onConnection = { core ->
                val connection = core.public()
                connection.acceptEachStream {
                    val stream = this as QuicStream
                    for (step in cue) {
                        when (step) {
                            is Send.Bytes ->
                                assertIs<StreamWrite.Written>(
                                    stream.send.seam.writeAndFree(bytes(count(step.from, step.until))),
                                )
                            is Send.Frames -> assertIs<StreamWrite.Written>(stream.send.seam.writeAndFree(bytes(framed(step.lengths))))
                            Send.Finish -> assertIs<StreamWrite.Written>(stream.send.seam.writeEnd())
                            Send.Close -> connection.close()
                        }
                    }
                }
            }) { server ->
                val core = connectCore(realClock, server.port, loops = loops).connection
                val client = core.public()
                val (send, receive) = client.open().getOrElse { throw AssertionError("no stream was opened: $it") }
                // The server learns of the stream by its first byte.
                assertIs<StreamWrite.Written>(send.seam.writeAndFree(bytes(count(0, 1))))
                try {
                    body(cue, receive, core)
                } finally {
                    cue.close()
                    client.close()
                }
            }
        }

    /** A keeping read whose block must run: its value. */
    private suspend inline fun <R> QuicReceiveStream.keeping(
        atLeast: ReadAtLeast = ReadAtLeast.Any,
        block: (ReadBuffer) -> R,
    ): R = seam.readKeeping(atLeast = atLeast, block = block).getOrElse { throw AssertionError("the read had no bytes: $it") }

    private fun ReadBuffer.take(bytes: Int): ByteArray = ByteArray(bytes) { readByte() }

    private fun ReadBuffer.takeAll(): ByteArray = take(remaining())

    private class Collect : QuicStreamReceiver {
        private val got = ArrayList<Byte>()
        val end = CompletableDeferred<End>()

        override fun onBytes(bytes: ReadBuffer) {
            while (bytes.remaining() > 0) got.add(bytes.readByte())
        }

        override fun onEnd(end: End) {
            this.end.complete(end)
        }

        fun bytes(): ByteArray = got.toByteArray()
    }

    private fun fail(why: String): Nothing = throw AssertionError(why)

    private fun count(
        from: Int,
        until: Int,
    ) = ByteArray(until - from) { (from + it).toByte() }

    private fun framed(lengths: List<Int>): ByteArray {
        val out = ArrayList<Byte>(lengths.sum() + lengths.size * HEADER)
        lengths.forEachIndexed { index, length ->
            out.add((length shr 8).toByte())
            out.add(length.toByte())
            repeat(length) { out.add((index + it).toByte()) }
        }
        return out.toByteArray()
    }

    private fun bytes(content: ByteArray): ReadBuffer =
        BufferPool.io.allocate(content.size.bytes).apply {
            writeBytes(content)
            resetForRead()
        }

    private companion object {
        const val FRAME = 5_000
        const val PIECE = 50
        const val HEADER = 2
        const val FRAMES = 400
        const val MAX_FRAME = 3_000
        val SHORT = 100.milliseconds
        val WAIT = 10.seconds
    }
}
