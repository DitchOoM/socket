package com.ditchoom.http.h3

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.quic.FrameSlot
import com.ditchoom.quic.NextFrame
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamOrigin
import com.ditchoom.quic.QuicStreamReceiver
import com.ditchoom.quic.ReadAtLeast
import com.ditchoom.quic.StreamReceive
import com.ditchoom.testkit.evidence.PerfEvidence
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.jit.settledRounds
import com.ditchoom.transport.Deadline
import com.ditchoom.transport.TransportConfig
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * What HTTP/3 allocates to read one DATA frame off a QUIC stream: the stream lends the same buffer each read, as the
 * core does, so anything counted is HTTP/3's own read path.
 */
class Http3ReadAllocationTest {
    @Test
    fun aDataChunkIsReadInPlaceWithABoundedAllocation() {
        val stream = LendingStream(dataFrame(PAYLOAD))
        val pool = BufferPool(threadingMode = ThreadingMode.MultiThreaded, factory = BufferFactory.Default)
        val reader = readerOf(H3Stream.incoming(stream, pool, TransportConfig.Default))
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val perChunk =
            recordedBlocking {
                repeat(WARM_UP) { checkChunk(reader.nextFrame()) }
                // The least of rounds run on settled code: a one-off charge (a JIT compile request) lands in one round, not all.
                settledRounds(ROUNDS) {
                    val before = threads.getThreadAllocatedBytes(Thread.currentThread().threadId())
                    repeat(MEASURED) { checkChunk(reader.nextFrame()) }
                    (threads.getThreadAllocatedBytes(Thread.currentThread().threadId()) - before).toDouble() / MEASURED
                }.min()
            }
        println("[http3 read allocation] %.1f bytes per %d-byte DATA chunk".format(perChunk, PAYLOAD))
        PerfEvidence.record(
            Http3ReadAllocationTest::class.java,
            "dataChunkRead",
            "bytes per DATA chunk read",
            perChunk,
            "bytes",
            MAX_BYTES_PER_CHUNK,
        )
        assertTrue(perChunk < MAX_BYTES_PER_CHUNK, "reading a DATA chunk allocated %.1f bytes".format(perChunk))
    }

    @Test
    fun aDataChunkIsTheStreamsOwnBytes() {
        val lent = dataFrame(PAYLOAD)
        val pool = BufferPool(threadingMode = ThreadingMode.MultiThreaded, factory = BufferFactory.Default)
        val reader = readerOf(H3Stream.incoming(LendingStream(lent), pool, TransportConfig.Default))
        recordedBlocking {
            val data = reader.nextFrame()
            assertIs<Http3Frame.Data>(data)
            val first = lent.limit() - PAYLOAD
            lent[first] = 0x5A.toByte()
            assertEquals(0x5A, data.payload[data.payload.position()].toInt(), "the chunk is a copy of the stream's bytes")
        }
    }

    // Allocates nothing: kotlin.test's assertIs and assertEquals allocate a type reference and boxed Ints unless the
    // JIT inlines them, which it does not in a test JVM whose other tests made those calls megamorphic.
    private fun checkChunk(frame: Http3Frame?) {
        if (frame !is Http3Frame.Data || frame.payload.remaining() != PAYLOAD) {
            throw AssertionError("not a $PAYLOAD-byte DATA chunk: $frame")
        }
    }

    /** A stream that lends [frame] again each read, as the core lends its one buffer, and never ends. */
    private class LendingStream(
        private val frame: PlatformBuffer,
    ) : SeamReceiveStream() {
        override val id = QuicStreamId(2)
        override val readPolicy: Deadline = Deadline.Within(15.seconds)
        override val origin: QuicStreamOrigin = QuicStreamOrigin.Confirmed

        override fun markReplaySafe() {}

        override suspend fun readNext(policy: Deadline): Any = lend()

        override fun readDone(bytes: ReadBuffer) {}

        override suspend fun readNextKeeping(
            policy: Deadline,
            atLeast: ReadAtLeast,
        ): Any = if (frame.remaining() > 0) frame else lend()

        override fun readKept(bytes: ReadBuffer) {}

        private val view = HeldView(frame)
        private val received = FrameSlot()

        // The frame's head, decoded where it lies in the one buffer, as the core receives it.
        override suspend fun <T> receiveNext(
            decoder: Decoder<T>,
            framing: FrameDetector,
            maxFrameBytes: ByteCount,
            policy: Deadline,
        ): NextFrame<T> {
            if (frame.remaining() == 0) lend()
val size = framing.frameSize(view).foldTotal({ it.toInt() }, { error("no size") }, { error("unframed") })
            val start = frame.position()
            val limit = frame.limit()
            frame.setLimit(start + size)
            val value = decoder.decode(frame, DecodeContext.Empty)
            frame.setLimit(limit)
            frame.position(start + size)
            return received.holding(value)
        }

        override fun receiveDone() = Unit

        private fun lend(): ReadBuffer {
            frame.position(0)
            return frame
        }

        override fun stop(code: QuicAppErrorCode) {}

        override fun receive(receiver: QuicStreamReceiver): StreamReceive = throw UnsupportedOperationException("reads")
    }

    private companion object {
        const val PAYLOAD = 1200
        const val WARM_UP = 50_000
        const val MEASURED = 50_000
        const val ROUNDS = 5

        // 512 with escape analysis off: the frame, its view of the lent bytes and the read's suspend frames; less as
        // the JIT removes some. Half a chunk, so a copy of any chunk fails it.
        const val MAX_BYTES_PER_CHUNK = 600.0

        fun readerOf(stream: H3Stream): Http3StreamReader = Http3StreamReader(stream)

        /** One DATA frame: type 0x00, a two-byte length, then [payload] bytes. */
        fun dataFrame(payload: Int): PlatformBuffer {
            val frame = BufferFactory.Default.allocate((3 + payload).bytes)
            frame.writeByte(0x00)
            frame.writeByte((0x40 or (payload shr 8)).toByte())
            frame.writeByte((payload and 0xFF).toByte())
            repeat(payload) { frame.writeByte(it.toByte()) }
            frame.resetForRead()
            return frame
        }
    }
}
