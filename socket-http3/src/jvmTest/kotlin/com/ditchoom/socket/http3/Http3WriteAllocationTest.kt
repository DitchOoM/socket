package com.ditchoom.socket.http3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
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
    fun aBodyChunkIsSentWithABoundedAllocation() {
        val send = InPlaceSend()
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
        println("[http3 send allocation] %.1f bytes per %d-byte DATA chunk".format(perChunk, PAYLOAD))
        assertTrue(send.taken > 0, "the stream took no bytes: the test proves nothing")
        assertTrue(perChunk < MAX_BYTES_PER_CHUNK, "sending a DATA chunk allocated %.1f bytes".format(perChunk))
    }

    private fun responseOver(send: QuicSendStream): Http3ServerResponse {
        val pool = BufferPool(threadingMode = ThreadingMode.MultiThreaded, factory = BufferFactory.Default)
        return Http3ServerResponse(H3Stream.sendOnly(send, pool, TransportConfig()), pool, TransportConfig()) {
            BufferFactory.Default.allocate(0).also { it.resetForRead() }
        }
    }

    /** A stream that encodes or copies every send into the one buffer, as the core's open chunk takes a value that fits. */
    private class InPlaceSend : QuicSendStream {
        private val chunk: PlatformBuffer = BufferFactory.Default.allocate(64 * 1024)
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
            encoder.encode(chunk, value, EncodeContext.Empty)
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

    private companion object {
        const val PAYLOAD = 1200
        const val WARM_UP = 50_000
        const val MEASURED = 20_000
        const val ROUNDS = 5

        // HTTP/3's own share: the suspend frames of the body write and the stream's send. A staged copy of the chunk, or a
        // frame object per chunk, fails it.
        const val MAX_BYTES_PER_CHUNK = 100.0
    }
}
