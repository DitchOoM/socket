@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.http.h3.OwnedStream
import com.ditchoom.io.Deadline
import com.ditchoom.io.WriteResult
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.FrameSlot
import com.ditchoom.quic.NextFrame
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamReceiver
import com.ditchoom.quic.ReadAtLeast
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.StreamReceive
import com.ditchoom.quic.WaitEnd
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** HTTP/3 frames read off a QUIC stream through the production seam, wherever the stream's reads cut them. */
class Http3InPlaceReadTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    @Test
    fun framesCutAtEveryByteReadTheSame() =
        recordedTest {
            val wire = settingsBytes() + frameBytes(Http3Frame.Headers(bufferOf(List(40) { it }))) + dataBytes(300) + goAwayBytes()
            for (cut in 1 until wire.size) {
                val read = readAll(listOf(wire.subList(0, cut), wire.subList(cut, wire.size)))
                assertEquals(expectedOf(wire), read, "cut at $cut")
            }
            assertEquals(expectedOf(wire), readAll(wire.map { listOf(it) }), "a byte per read")
        }

    @Test
    fun aFrameHeaderCutInsideItsLengthVarintIsReadWhole() =
        recordedTest {
            // DATA, then a two-byte length (0x41 0x2C = 300): the read ends after the length's first byte.
            val wire = dataBytes(300)
            val read = readAll(listOf(wire.subList(0, 2), wire.subList(2, wire.size)))
            assertEquals(expectedOf(wire), read)
        }

    @Test
    fun aDataFrameLargerThanAReadArrivesInPiecesAsTheReadsCutIt() =
        recordedTest {
            val wire = dataBytes(10_000)
            val reader = readerOver(ScriptedPeer(wire.chunked(1_000)))
            val pieces = mutableListOf<Int>()
            val body = mutableListOf<Int>()
            while (true) {
                val frame = reader.nextFrame() ?: break
                val data = assertIs<Http3Frame.Data>(frame)
                pieces += data.payload.remaining()
                body += data.payload.toIntList()
            }
            assertEquals(List(10_000) { it and 0xFF }, body)
            assertTrue(pieces.size > 1, "a DATA frame larger than a read came in one piece, joined: $pieces")
            assertTrue(pieces.all { it <= 1_000 }, "a piece longer than the read it arrived in: $pieces")
        }

    @Test
    fun aFinInsideAFrameIsATruncatedFrame() =
        recordedTest {
            val settings = settingsBytes()
            val cutSettings = readerOver(ScriptedPeer(listOf(settings.dropLast(1))))
            val cut = assertFailsWith<Http3StreamException> { cutSettings.nextFrame() }
            assertIs<Http3Violation.Frame.FrameTruncatedAtEnd>(cut.violation)
            assertEquals(Http3ErrorCode.FRAME_ERROR, cut.errorCode)

            val cutHeader = readerOver(ScriptedPeer(listOf(dataBytes(300).take(2))))
            assertIs<Http3Violation.Frame.FrameTruncatedAtEnd>(assertFailsWith<Http3StreamException> { cutHeader.nextFrame() }.violation)

            val cutData = readerOver(ScriptedPeer(listOf(dataBytes(300).take(100))))
            val bodyRead = mutableListOf<Int>()
            val ended =
                assertFailsWith<Http3StreamException> {
                    while (true) bodyRead += assertIs<Http3Frame.Data>(cutData.nextFrame()).payload.toIntList()
                }
            assertIs<Http3Violation.Frame.FrameTruncatedAtEnd>(ended.violation)
            assertEquals(List(97) { it and 0xFF }, bodyRead)
        }

    @Test
    fun aFrameLargerThanAReadCanWaitForIsJoinedWhole() =
        recordedTest {
            val section = List(ReadAtLeast.MAX_BYTES.toIntClamped() + 3_000) { (it * 7) and 0xFF }
            val wire = frameBytes(Http3Frame.Headers(bufferOf(section))) + settingsBytes()
            val reader = readerOver(ScriptedPeer(wire.chunked(1_000)))
            val headers = assertIs<Http3Frame.Headers>(reader.nextFrame())
            assertEquals(section, headers.encodedFieldSection.toIntList())
            assertEquals(settings(), reader.nextFrame())
            assertNull(reader.nextFrame())
        }

    @Test
    fun aPeerResetBetweenFramesReachesTheCallerWithThePeersCode() =
        recordedTest {
            val reader = readerOver(ResetPeer(listOf(settingsBytes()), PEER_CODE))
            assertEquals(settings(), reader.nextFrame())
            assertEquals(peerReset(), assertFailsWith<Http3StreamException> { reader.nextFrame() }.violation)
        }

    @Test
    fun aPeerResetInsideAFrameKeepsThePeersCode() =
        recordedTest {
            val reader = readerOver(ResetPeer(listOf(settingsBytes().take(3)), PEER_CODE))
            assertEquals(peerReset(), assertFailsWith<Http3StreamException> { reader.nextFrame() }.violation)
        }

    @Test
    fun aPeerResetInsideAFrameHeaderKeepsThePeersCode() =
        recordedTest {
            val reader = readerOver(ResetPeer(listOf(settingsBytes().take(1)), PEER_CODE))
            assertEquals(peerReset(), assertFailsWith<Http3StreamException> { reader.nextFrame() }.violation)
        }

    @Test
    fun aPeerResetOfAQpackStreamReachesTheCallerWithThePeersCode() =
        recordedTest {
            val stream = h3StreamOf(FakeReceive(2, ResetPeer(emptyList(), PEER_CODE)), pool, TransportConfig.Default.leaked())
            val reader = QpackInstructionReader.encoder(stream, pool)
            val reset = assertFailsWith<Http3StreamException> { reader.next() }
            assertEquals(Http3Violation.Streams.QpackStreamReset(PEER_CODE), reset.violation)
        }

    @Test
    fun aFrameTheConnectionHeldInPiecesAtItsEndIsStillRead() =
        recordedTest {
            val settings = settingsBytes()
            val reader = readerOver(EndedConnection(listOf(settings.take(3), settings.drop(3))))
            assertEquals(settings(), reader.nextFrame())
            val gone = assertFailsWith<Http3TransportException> { reader.nextFrame() }
            assertIs<Http3TransportFailure.Gone.ConnectionEnded>(gone.failure)
        }

    @Test
    fun aFrameCutByTheConnectionsEndIsTheConnectionsEnd() =
        recordedTest {
            val reader = readerOver(EndedConnection(listOf(settingsBytes().take(3))))
            val gone = assertFailsWith<Http3TransportException> { reader.nextFrame() }
            assertIs<Http3TransportFailure.Gone.ConnectionEnded>(gone.failure)
        }

    private suspend fun readAll(reads: List<List<Int>>): List<Any> {
        val reader = readerOver(ScriptedPeer(reads))
        val frames = mutableListOf<Any>()
        val body = mutableListOf<Int>()
        while (true) {
            when (val frame = reader.nextFrame() ?: break) {
                is Http3Frame.Data -> body += frame.payload.toIntList()
                is Http3Frame.Headers -> frames += "HEADERS" to frame.encodedFieldSection.toIntList()
                else -> frames += frame
            }
        }
        return frames + listOf(body)
    }

    private fun expectedOf(wire: List<Int>): List<Any> {
        val reader = HandwrittenHttp3FrameCodec
        val buffer = bufferOf(wire)
        val frames = mutableListOf<Any>()
        val body = mutableListOf<Int>()
        while (buffer.remaining() > 0) {
            when (val frame = reader.decode(buffer, com.ditchoom.buffer.codec.DecodeContext.Empty)) {
                is Http3Frame.Data -> body += frame.payload.toIntList()
                is Http3Frame.Headers -> frames += "HEADERS" to frame.encodedFieldSection.toIntList()
                else -> frames += frame
            }
        }
        return frames + listOf(body)
    }

    /**
     * A peer stream whose reads deliver [reads] as they are cut, then [end]: [PeerConnectionGone] is the connection
     * ending under it.
     */
    private class ScriptedPeer(
        reads: List<List<Int>>,
        private val end: Outcome<ReadBuffer, Failure> = Outcome.failed(End.PeerFinished),
    ) : OwnedStream {
        private val queue = ArrayDeque(reads)
        override val isOpen: Boolean get() = queue.isNotEmpty()
        override val readPolicy: Deadline = Deadline.Within(15.seconds)
        override val writePolicy: Deadline = Deadline.Within(15.seconds)

        override suspend fun read(deadline: Duration): Outcome<ReadBuffer, Failure> =
            queue.removeFirstOrNull()?.let { Outcome.ok(bufferOf(it)) } ?: end

        override suspend fun writeAvailable(
            buffer: ReadBuffer,
            deadline: Duration,
        ): WriteResult = throw UnsupportedOperationException("read-only peer stream")

        override suspend fun close() = Unit
    }

    /** A peer stream that delivers [reads] as they are cut, then resets the stream with [code]. */
    private class ResetPeer(
        reads: List<List<Int>>,
        private val code: Long,
    ) : OwnedStream {
        private val queue = ArrayDeque(reads)
        override val isOpen: Boolean get() = queue.isNotEmpty()
        override val readPolicy: Deadline = Deadline.Within(15.seconds)
        override val writePolicy: Deadline = Deadline.Within(15.seconds)

        override suspend fun read(deadline: Duration): Outcome<ReadBuffer, Failure> =
            queue.removeFirstOrNull()?.let { Outcome.ok(bufferOf(it)) } ?: throw PeerStreamReset(code)

        override suspend fun writeAvailable(
            buffer: ReadBuffer,
            deadline: Duration,
        ): WriteResult = throw UnsupportedOperationException("read-only peer stream")

        override suspend fun close() = Unit
    }

    /**
     * A stream whose connection has ended holding [pieces] for it: as the core shows them after the end, a piece at a
     * time, never joined; a read that needs more than a piece is answered the end, and the piece stays kept.
     */
    private class EndedConnection(
        pieces: List<List<Int>>,
    ) : SeamReceiveStream() {
        private val held = ArrayDeque(pieces.map { bufferOf(it) })
        private var kept: List<ReadBuffer> = emptyList()
        private var framed: List<ReadBuffer> = emptyList()
        private val end = ScopedRead.End.ConnectionEnded(QuicConnectionEnd.Closed.ByPeer.Protocol(QuicError.NoError))
        private val received = FrameSlot()
        override val id = QuicStreamId(3)
        override val readPolicy: Deadline = Deadline.Within(15.seconds)

        override suspend fun readNext(policy: Deadline): Any = readNextKeeping(WaitEnd.of(policy.toDuration(), clock), ReadAtLeast.Any)

        override fun readDone(bytes: ReadBuffer) {}

        override suspend fun readNextKeeping(
            until: WaitEnd,
            atLeast: ReadAtLeast,
        ): Any {
            val next = kept.firstOrNull() ?: held.removeFirstOrNull() ?: return end
            kept = emptyList()
            if (next.remaining() >= atLeast.bytes.toIntClamped()) return next
            kept = listOf(next)
            return ScopedRead.EndedShort(end)
        }

        override fun readKept(bytes: ReadBuffer) {
            if (bytes.remaining() > 0) kept = listOf(bytes)
        }

        // A frame in a piece is received; one cut across pieces is the end, the piece kept, as the core answers it.
        override suspend fun <T> receiveNext(
            decoder: Decoder<T>,
            framing: FrameDetector,
            maxFrameBytes: ByteCount,
            until: WaitEnd,
        ): NextFrame<T> {
            val next = readNextKeeping(until, ReadAtLeast.Any) as? ReadBuffer ?: return end
            return when (val frame = frameAt(next, decoder, framing, maxFrameBytes.toIntClamped())) {
                is HeldFrame.Whole -> {
                    framed = listOf(next)
                    received.holding(frame.value)
                }
                is HeldFrame.Partial -> {
                    kept = listOf(next)
                    ScopedRead.EndedShort(end)
                }
                is HeldFrame.Refused -> {
                    kept = listOf(next)
                    ScopedRead.Broken(frame.failure)
                }
            }
        }

        override fun receiveDone() {
            framed.forEach { readKept(it) }
            framed = emptyList()
        }

        override fun stop(code: QuicAppErrorCode) {}

        override fun receive(receiver: QuicStreamReceiver): StreamReceive = throw UnsupportedOperationException("HTTP/3 reads")
    }

    private companion object {
        const val PEER_CODE = 0x10cL

        fun peerReset() = Http3Violation.StreamResetByPeer(PEER_CODE)

        val pool = BufferPool(threadingMode = ThreadingMode.MultiThreaded, factory = FixtureBuffers)

        fun readerOver(peer: OwnedStream): Http3StreamReader = readerOver(FakeReceive(3, peer))

        fun readerOver(receive: QuicReceiveStream): Http3StreamReader =
            frameReaderOf(h3StreamOf(receive, pool, TransportConfig.Default.leaked()))

        fun frameReaderOf(stream: H3Stream): Http3StreamReader = Http3StreamReader(stream)

        fun bufferOf(bytes: List<Int>): ReadBuffer {
            val buffer = FixtureBuffers.allocate((bytes.size.coerceAtLeast(1)).bytes)
            for (b in bytes) buffer.writeByte(b.toByte())
            buffer.resetForRead()
            return buffer
        }

        fun ReadBuffer.toIntList(): List<Int> = (0 until remaining()).map { get(position() + it).toInt() and 0xFF }

        fun frameBytes(frame: Http3Frame): List<Int> {
            val buffer = FixtureBuffers.allocate((64 * 1024).bytes)
            HandwrittenHttp3FrameCodec.encode(buffer, frame, EncodeContext.Empty)
            buffer.resetForRead()
            return buffer.toIntList()
        }

        fun settings() =
            Http3Frame.Settings(
                listOf(
                    Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, 0L),
                    Http3Setting(Http3SettingId.MAX_FIELD_SECTION_SIZE, 16_383L),
                ),
            )

        fun settingsBytes(): List<Int> = frameBytes(settings())

        fun goAwayBytes(): List<Int> = frameBytes(Http3Frame.GoAway(4L))

        fun dataBytes(size: Int): List<Int> = frameBytes(Http3Frame.Data(bufferOf(List(size) { it and 0xFF })))
    }
}
