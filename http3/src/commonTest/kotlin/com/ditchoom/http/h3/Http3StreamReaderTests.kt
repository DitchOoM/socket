@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.http.h3.OwnedStream
import com.ditchoom.io.Deadline
import com.ditchoom.io.WriteResult
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class Http3StreamReaderTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private fun pool() =
        BufferPool(
            threadingMode = ThreadingMode.SingleThreaded,
            maxPoolSize = 8,
            defaultBufferSize = 256.bytes,
            factory = FixtureBuffers,
        )

    private fun reader(stream: OwnedStream) = frameReaderOver(stream)

    /** Serializes [frame] to its RFC 9114 §7.1 bytes. */
    private fun frameBytes(frame: Http3Frame): List<Int> {
        val buf = FixtureBuffers.allocate(256.bytes)
        HandwrittenHttp3FrameCodec.encode(buf, frame, EncodeContext.Empty)
        buf.resetForRead()
        return (0 until buf.remaining()).map { buf.readByte().toInt() and 0xFF }
    }

    private fun dataChunk(bytes: List<Int>): Outcome<ReadBuffer, Failure> {
        val buf = FixtureBuffers.allocate((bytes.size.coerceAtLeast(1)).bytes)
        for (b in bytes) buf.writeByte(b.toByte())
        buf.resetForRead()
        return Outcome.ok(buf)
    }

    private fun ReadBuffer.toIntList(): List<Int> = (0 until remaining()).map { get(position() + it).toInt() and 0xFF }

    private fun settings() =
        Http3Frame.Settings(
            listOf(
                Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, 0L),
                Http3Setting(Http3SettingId.QPACK_BLOCKED_STREAMS, 0L),
            ),
        )

    private fun dataFrame(vararg payload: Int): Http3Frame.Data {
        val buf = FixtureBuffers.allocate((payload.size.coerceAtLeast(1)).bytes)
        for (b in payload) buf.writeByte(b.toByte())
        buf.resetForRead()
        return Http3Frame.Data(buf)
    }

    /** A [OwnedStream] that hands out a fixed script of [Outcome<ReadBuffer>]s, then [End.PeerFinished]. */
    private class ScriptedByteStream(
        results: List<Outcome<ReadBuffer, Failure>>,
    ) : OwnedStream {
        private val queue = ArrayDeque(results)
        override val isOpen: Boolean get() = queue.isNotEmpty()
        override val readPolicy: Deadline = Deadline.Within(15.seconds)
        override val writePolicy: Deadline = Deadline.Within(15.seconds)

        override suspend fun read(deadline: Duration): Outcome<ReadBuffer, Failure> =
            if (queue.isEmpty()) Outcome.failed(End.PeerFinished) else queue.removeFirst()

        override suspend fun writeAvailable(
            buffer: ReadBuffer,
            deadline: Duration,
        ): WriteResult = throw UnsupportedOperationException("read-only test stream")

        override suspend fun close() = Unit
    }

    // --- happy path ---------------------------------------------------------

    @Test
    fun nextFrame_returnsSettings_thenNullAtEnd() =
        recordedTest {
            val r = reader(ScriptedByteStream(listOf(dataChunk(frameBytes(settings())), Outcome.failed(End.PeerFinished))))
            assertEquals(settings(), r.nextFrame())
            assertNull(r.nextFrame())
        }

    @Test
    fun nextFrame_readsMultipleFramesInOneChunk() =
        recordedTest {
            val bytes = frameBytes(settings()) + frameBytes(dataFrame(0x41, 0x42, 0x43))
            val r = reader(ScriptedByteStream(listOf(dataChunk(bytes))))
            assertEquals(settings(), r.nextFrame())
            val data = r.nextFrame()
            assertIs<Http3Frame.Data>(data)
            assertEquals(listOf(0x41, 0x42, 0x43), data.payload.toIntList())
            assertNull(r.nextFrame())
        }

    @Test
    fun nextFrame_reassemblesFrameSplitAcrossReads() =
        recordedTest {
            // Settings frame delivered one byte at a time — header and payload straddle reads.
            val bytes = frameBytes(settings())
            val r = reader(ScriptedByteStream(bytes.map { dataChunk(listOf(it)) } + Outcome.failed(End.PeerFinished)))
            assertEquals(settings(), r.nextFrame())
            assertNull(r.nextFrame())
        }

    @Test
    fun nextFrame_headerAndPayloadInSeparateReads() =
        recordedTest {
            // Split exactly between the 2-byte header (type+len) and the 3-byte payload.
            val bytes = frameBytes(dataFrame(0x78, 0x79, 0x7A))
            val r = reader(ScriptedByteStream(listOf(dataChunk(bytes.take(2)), dataChunk(bytes.drop(2)), Outcome.failed(End.PeerFinished))))
            val data = r.nextFrame()
            assertIs<Http3Frame.Data>(data)
            assertEquals(3, data.payload.remaining())
            assertNull(r.nextFrame())
        }

    // --- error paths --------------------------------------------------------

    @Test
    fun nextFrame_aControlFrameDeclaredPastTheReadBound_isRefusedOnItsHeaderAlone() =
        recordedTest {
            // A SETTINGS frame (type 0x04) declaring 20 MiB, and nothing of its payload on the wire: the reader refuses it from
            // the header (the bound is 16 MiB - 1), never waiting for, or holding, bytes it will not take. Had it waited, the
            // stream's end would have been reported as a truncated frame instead.
            val declared = 20 * 1024 * 1024
            val header =
                listOf(0x04, 0x80 or (declared ushr 24), (declared ushr 16) and 0xFF, (declared ushr 8) and 0xFF, declared and 0xFF)
            val r = reader(ScriptedByteStream(listOf(dataChunk(header), Outcome.failed(End.PeerFinished))))
            val e = assertFailsWith<Http3StreamException> { r.nextFrame() }
            assertEquals(
                Http3Violation.Abuse.FrameOverReadBound((header.size + declared).bytes, MAX_RECEIVED_FRAME_BYTES.bytes),
                e.violation,
            )
        }

    @Test
    fun nextFrame_truncatedHeaderAtEnd_throws() =
        recordedTest {
            // A lone type byte (no length varint) then FIN.
            val r = reader(ScriptedByteStream(listOf(dataChunk(listOf(0x04)), Outcome.failed(End.PeerFinished))))
            assertFailsWith<Http3StreamException> { r.nextFrame() }
        }

    @Test
    fun nextFrame_truncatedPayloadAtEnd_throws() =
        recordedTest {
            // SETTINGS header promises N payload bytes; deliver the header plus one short byte.
            val bytes = frameBytes(settings())
            val r = reader(ScriptedByteStream(listOf(dataChunk(bytes.dropLast(1)), Outcome.failed(End.PeerFinished))))
            assertFailsWith<Http3StreamException> { r.nextFrame() }
        }

    @Test
    fun nextFrame_reset_throws() =
        recordedTest {
            val r =
                reader(ScriptedByteStream(listOf(dataChunk(frameBytes(settings()).take(1)), Outcome.failed(End.PeerReset(EndCode.None)))))
            // A double's reset scripts no code: the fake stream answers it as H3_REQUEST_CANCELLED.
            assertEquals(
                Http3Violation.StreamResetByPeer(Http3ErrorCode.REQUEST_CANCELLED),
                assertFailsWith<Http3StreamException> { r.nextFrame() }.violation,
            )
        }

    @Test
    fun nextFrame_drainsBufferedFramesAfterEnd_beforeReportingTruncation() =
        recordedTest {
            // One whole frame followed by a truncated one in the same buffer, then FIN: the whole
            // frame must come out first, and only the leftover partial frame is the error.
            val bytes = frameBytes(settings()) + frameBytes(settings()).dropLast(1)
            val r = reader(ScriptedByteStream(listOf(dataChunk(bytes), Outcome.failed(End.PeerFinished))))
            assertEquals(settings(), r.nextFrame())
            assertFailsWith<Http3StreamException> { r.nextFrame() }
        }

    @Test
    fun nextFrame_emptyStream_returnsNull() =
        recordedTest {
            assertNull(reader(ScriptedByteStream(listOf(Outcome.failed(End.PeerFinished)))).nextFrame())
        }

    // --- nextVarInt (uni stream-type prefix) --------------------------------

    @Test
    fun nextVarInt_thenFrames_onOneReader() =
        recordedTest {
            // A control stream: type prefix 0x00, then a SETTINGS frame — both off one reader.
            val bytes = listOf(Http3StreamType.CONTROL.toInt()) + frameBytes(settings())
            val r = reader(ScriptedByteStream(listOf(dataChunk(bytes), Outcome.failed(End.PeerFinished))))
            assertEquals(Http3StreamType.CONTROL, r.nextVarInt())
            assertEquals(settings(), r.nextFrame())
            assertNull(r.nextFrame())
        }

    @Test
    fun nextVarInt_reassemblesMultiByteVarintAcrossReads() =
        recordedTest {
            // 0x4040 = two-byte varint for 64; delivered one byte at a time.
            val r = reader(ScriptedByteStream(listOf(dataChunk(listOf(0x40)), dataChunk(listOf(0x40)), Outcome.failed(End.PeerFinished))))
            assertEquals(64L, r.nextVarInt())
        }

    @Test
    fun nextVarInt_streamEndsBeforeComplete_throws() =
        recordedTest {
            // First byte of a two-byte varint then FIN.
            val r = reader(ScriptedByteStream(listOf(dataChunk(listOf(0x40)), Outcome.failed(End.PeerFinished))))
            assertFailsWith<Http3StreamException> { r.nextVarInt() }
        }

    // --- buffer recycling ----------------------------------------------------
    // The reader releases the previous frame's wire buffer (and its borrowed payload view)
    // at the start of the next nextFrame() call — the documented end of the borrow window —
    // so pooled chunks actually return to the pool instead of leaking until GC.

    /** Writes [bytes] into a buffer acquired from [pool], ready to read. */
    private fun pooledChunk(
        pool: BufferPool,
        bytes: List<Int>,
    ): Outcome<ReadBuffer, Failure> {
        val buf = pool.acquire(bytes.size.bytes)
        for (b in bytes) buf.writeByte(b.toByte())
        buf.resetForRead()
        return Outcome.ok(buf)
    }

    @Test
    fun recycling_exactFitPooledChunk_returnsToPoolOnNextCall() =
        recordedTest {
            val pool = pool()
            // One chunk carrying exactly one DATA frame: the processor hands the chunk itself
            // to the reader (zero-copy transfer), so only the reader can return it to the pool.
            val chunk = pooledChunk(pool, frameBytes(dataFrame(0x01, 0x02)))
            val r = frameReaderOver(ScriptedByteStream(listOf(chunk, Outcome.failed(End.PeerFinished))))

            val data = r.nextFrame()
            assertIs<Http3Frame.Data>(data)
            // The borrow window is open: the payload view must be readable now…
            assertEquals(listOf(0x01, 0x02), data.payload.toIntList())
            assertEquals(0, pool.stats().currentPoolSize)

            // …and the next call closes it, releasing chunk + payload refs back to the pool.
            assertNull(r.nextFrame())
            assertEquals(1, pool.stats().currentPoolSize)
        }

    @Test
    fun splitDataFrame_arrivesInThePiecesTheReadsCut() =
        recordedTest {
            val pool = pool()
            // The DATA frame straddles two chunks: its payload is handed out as each part arrives, never joined.
            val bytes = frameBytes(dataFrame(0x61, 0x62, 0x63))
            val stream = ScriptedByteStream(listOf(dataChunk(bytes.take(3)), dataChunk(bytes.drop(3)), Outcome.failed(End.PeerFinished)))
            val r = frameReaderOver(stream)

            assertEquals(listOf(0x61), assertIs<Http3Frame.Data>(r.nextFrame()).payload.toIntList())
            assertEquals(listOf(0x62, 0x63), assertIs<Http3Frame.Data>(r.nextFrame()).payload.toIntList())
            assertNull(r.nextFrame())
            assertEquals(0, pool.stats().poolMisses, "a piece was joined into a pooled copy")
        }

    @Test
    fun recycling_valueFrame_recyclesWireBytesImmediately() =
        recordedTest {
            val pool = pool()
            // SETTINGS decodes into owned values — nothing borrows the wire bytes, so the
            // exact-fit chunk goes back to the pool before the next call.
            val chunk = pooledChunk(pool, frameBytes(settings()))
            val r = frameReaderOver(ScriptedByteStream(listOf(chunk, Outcome.failed(End.PeerFinished))))

            assertEquals(settings(), r.nextFrame())
            assertEquals(1, pool.stats().currentPoolSize)
        }

    @Test
    fun recycling_release_recyclesRetainedFrame() =
        recordedTest {
            val pool = pool()
            val chunk = pooledChunk(pool, frameBytes(dataFrame(0x7F)))
            val r = frameReaderOver(ScriptedByteStream(listOf(chunk, Outcome.failed(End.PeerFinished))))

            assertIs<Http3Frame.Data>(r.nextFrame())
            assertEquals(0, pool.stats().currentPoolSize)
            // No further nextFrame: release() must close the borrow window itself.
            r.release()
            assertEquals(1, pool.stats().currentPoolSize)
        }

    @Test
    fun recycling_emptyPayload_doesNotFreeSharedEmptyBuffer() =
        recordedTest {
            // Two zero-length DATA frames: both payloads are the shared EMPTY_BUFFER singleton,
            // which must survive the first frame's recycle untouched.
            val bytes = frameBytes(dataFrame()) + frameBytes(dataFrame())
            val r = reader(ScriptedByteStream(listOf(dataChunk(bytes), Outcome.failed(End.PeerFinished))))

            val first = r.nextFrame()
            assertIs<Http3Frame.Data>(first)
            assertEquals(0, first.payload.remaining())
            val second = r.nextFrame()
            assertIs<Http3Frame.Data>(second)
            assertEquals(0, second.payload.remaining())
            assertNull(r.nextFrame())
        }
}
