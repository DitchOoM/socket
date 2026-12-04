package com.ditchoom.socket.http3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.quic.LentBuffer
import com.ditchoom.socket.quic.LentSend
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.QuicSendStream
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.SendEnd
import com.ditchoom.socket.quic.StreamSend
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.testkit.flight.recordedBlocking
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * What HTTP/3 allocates to send one body chunk: the stream encodes every value into the same memory, as the core's open
 * chunk takes a value that joins it, so anything counted is HTTP/3's own send path.
 */
class Http3WriteAllocationTest {
    @Test
    fun aBodyChunkIsSentWithABoundedAllocation() = measured(Through.Addressed, MAX_BYTES_PER_CHUNK)

    /**
     * The core encodes through a writer with no address of its own, so a body in native memory is copied through a view
     * of it: one view per DATA frame (at most 16 KiB), the only allocation that adds.
     */
    @Test
    fun aBodyChunkSentThroughAWriterWithNoAddressAddsOneViewOfIt() = measured(Through.NoAddress, MAX_BYTES_PER_CHUNK + MAX_VIEW_BYTES)

    private fun measured(
        through: Through,
        maxBytes: Double,
    ) {
        val send = InPlaceSend(through)
        val response = responseOver(send)
        val chunk = BufferFactory.Default.allocate(PAYLOAD)
        repeat(PAYLOAD) { chunk.writeByte(it.toByte()) }
        chunk.resetForRead()
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val perChunk =
            recordedBlocking {
                response.sendHeaders(200)
                repeat(WARM_UP) { response.writeBody(chunk) }
                // The least of several rounds: a one-off charge (a JIT compile request) lands in one round, not all.
                (0 until ROUNDS).minOf {
                    val before = threads.getThreadAllocatedBytes(Thread.currentThread().threadId())
                    repeat(MEASURED) { response.writeBody(chunk) }
                    (threads.getThreadAllocatedBytes(Thread.currentThread().threadId()) - before).toDouble() / MEASURED
                }
            }
        println("[http3 send allocation, $through] %.1f bytes per %d-byte DATA chunk".format(perChunk, PAYLOAD))
        assertTrue(send.taken > 0, "the stream took no bytes: the test proves nothing")
        assertTrue(perChunk < maxBytes, "sending a DATA chunk allocated %.1f bytes".format(perChunk))
    }

    /** What the stream encodes through: its memory itself, or a writer over it with no address, as the core's is. */
    private enum class Through { Addressed, NoAddress }

    private fun responseOver(send: QuicSendStream): Http3ServerResponse {
        val pool = BufferPool(threadingMode = ThreadingMode.MultiThreaded, factory = BufferFactory.Default)
        return Http3ServerResponse(H3Stream.sendOnly(send, pool, TransportConfig())) {
            BufferFactory.Default.allocate(0).also { it.resetForRead() }
        }
    }

    /** A stream that encodes or copies every send into the one buffer, as the core's open chunk takes a value that fits. */
    private class InPlaceSend(
        through: Through,
    ) : QuicSendStream {
        private val chunk: PlatformBuffer = BufferFactory.Default.allocate(64 * 1024)
        private val writer: WriteBuffer =
            when (through) {
                Through.Addressed -> chunk
                Through.NoAddress -> NoAddressWriter(chunk)
            }
        var taken = 0L
        override val id = QuicStreamId(0)
        override val writePolicy: WritePolicy = WritePolicy.Bounded(15.seconds)

        override suspend fun write(
            bytes: ReadBuffer,
            end: SendEnd,
            policy: WritePolicy,
        ): StreamWrite {
            chunk.resetForWrite()
            taken += bytes.remaining()
            chunk.write(bytes)
            return StreamWrite.Written
        }

        override fun <T> trySend(
            value: T,
            encoder: Encoder<T>,
            end: SendEnd,
        ): StreamSend {
            chunk.resetForWrite()
            encoder.encode(writer, value, EncodeContext.Empty)
            taken += chunk.position()
            return StreamSend.Sent
        }

        override suspend fun <T> send(
            value: T,
            encoder: Encoder<T>,
            end: SendEnd,
            policy: WritePolicy,
        ): StreamWrite {
            trySend(value, encoder, end)
            return StreamWrite.Written
        }

        override suspend fun writeAndFinish(
            buffer: ReadBuffer,
            policy: WritePolicy,
        ): StreamWrite = write(buffer, SendEnd.Finish, policy)

        override suspend fun finish(): StreamWrite = StreamWrite.Written

        override fun reset(code: QuicAppErrorCode) = Unit

        override fun trySend(bytes: ReadBuffer): StreamSend = throw UnsupportedOperationException("HTTP/3 sends")

        override fun tryFinish(): StreamSend = throw UnsupportedOperationException("HTTP/3 sends")

        override fun tryFinish(lastBytes: ReadBuffer): StreamSend = throw UnsupportedOperationException("HTTP/3 sends")

        override fun lend(size: Int): LentBuffer = throw UnsupportedOperationException("HTTP/3 sends")

        override fun trySend(lent: LentBuffer): LentSend = throw UnsupportedOperationException("HTTP/3 sends")

        override fun tryFinish(lent: LentBuffer): LentSend = throw UnsupportedOperationException("HTTP/3 sends")

        override suspend fun send(
            lent: LentBuffer,
            policy: WritePolicy,
        ): LentSend = throw UnsupportedOperationException("HTTP/3 sends")

        override suspend fun sendAndFinish(
            lent: LentBuffer,
            policy: WritePolicy,
        ): LentSend = throw UnsupportedOperationException("HTTP/3 sends")
    }

    /** Writes into [into] through no address of its own, as the core's value writer does. */
    private class NoAddressWriter(
        private val into: PlatformBuffer,
    ) : WriteBuffer {
        override val byteOrder: ByteOrder get() = into.byteOrder

        override fun position(): Int = into.position()

        override fun position(newPosition: Int) = into.position(newPosition)

        override fun limit(): Int = into.limit()

        override fun setLimit(limit: Int) = into.setLimit(limit)

        override fun resetForWrite() {
            into.resetForWrite()
        }

        override fun writeByte(byte: Byte): WriteBuffer = apply { into.writeByte(byte) }

        override fun writeShort(short: Short): WriteBuffer = apply { into.writeShort(short) }

        override fun writeInt(int: Int): WriteBuffer = apply { into.writeInt(int) }

        override fun writeLong(long: Long): WriteBuffer = apply { into.writeLong(long) }

        override fun set(
            index: Int,
            byte: Byte,
        ): WriteBuffer = apply { into[index] = byte }

        override fun writeBytes(
            bytes: ByteArray,
            offset: Int,
            length: Int,
        ): WriteBuffer = apply { into.writeBytes(bytes, offset, length) }

        override fun writeString(
            text: CharSequence,
            charset: Charset,
        ): WriteBuffer = apply { into.writeString(text, charset) }

        override fun write(buffer: ReadBuffer) = into.write(buffer)
    }

    private companion object {
        const val PAYLOAD = 1200
        const val WARM_UP = 50_000
        const val MEASURED = 20_000
        const val ROUNDS = 5

        // HTTP/3's own share, 64 measured: the suspend frames of the body write and the stream's send (504 before A7, with
        // a frame object and a staged copy per chunk). A staged copy of the chunk, or a frame object per chunk, fails it.
        const val MAX_BYTES_PER_CHUNK = 100.0

        // A view of the body and what the copy through it costs on JVM: 272 measured. Gone once the core's writer has an
        // address or a ranged bulk write.
        const val MAX_VIEW_BYTES = 300.0
    }
}
