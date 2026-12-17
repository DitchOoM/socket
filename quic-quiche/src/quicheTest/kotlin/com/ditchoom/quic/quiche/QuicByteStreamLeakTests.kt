package com.ditchoom.quic.quiche

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.use
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.leakkit.leaked
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.read
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.TransportConfig
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** A [QuicByteStream]'s writes and close leave no buffer of the caller's factory unfreed. */
class QuicByteStreamLeakTests {
    @Test
    fun stream_writeAndRead_usePattern_noLeaks() =
        recordedTest {
            val factory = TrackingBufferFactory()
            val (clientSide, serverSide) = MemoryByteStreams.createPair(TransportConfig.Default.leaked().withBufferFactory(factory))
            val stream = QuicByteStream(QuicStreamId(0), clientSide)

            // Write with use {} — buffer freed automatically after write
            factory.allocate(4.bytes).use { buf ->
                buf.writeBytes("test".encodeToByteArray())
                buf.resetForRead()
                stream.writeAvailable(buf, 5.seconds)
            }

            // Read and free the received buffer
            val result = serverSide.read(5.seconds)
            assertIs<ReadBuffer>(result.bufferOrNull()).freeIfNeeded()

            stream.close()
            serverSide.close()

            factory.assertNoLeaks()
        }

    @Test
    fun stream_multipleWritesThenClose_noLeaks() =
        recordedTest {
            val factory = TrackingBufferFactory()
            val (clientSide, serverSide) = MemoryByteStreams.createPair(TransportConfig.Default.leaked().withBufferFactory(factory))
            val stream = QuicByteStream(QuicStreamId(0), clientSide)

            repeat(5) { i ->
                factory.allocate(1.bytes).use { buf ->
                    buf.writeByte(i.toByte())
                    buf.resetForRead()
                    stream.writeAvailable(buf, 5.seconds)
                }
            }

            // Read all on server and free each
            repeat(5) {
                val result = serverSide.read(5.seconds)
                assertIs<ReadBuffer>(result.bufferOrNull()).freeIfNeeded()
            }

            stream.close()
            serverSide.close()

            factory.assertNoLeaks()
        }

    @Test
    fun stream_closeWithoutReading_writeBufferFreed() =
        recordedTest {
            val factory = TrackingBufferFactory()
            val (clientSide, serverSide) = MemoryByteStreams.createPair(TransportConfig.Default.leaked().withBufferFactory(factory))
            val stream = QuicByteStream(QuicStreamId(0), clientSide)

            factory.allocate(4.bytes).use { buf ->
                buf.writeBytes("lost".encodeToByteArray())
                buf.resetForRead()
                stream.writeAvailable(buf, 5.seconds)
            }
            // Our write buffer is freed by use{}. MemoryByteStreams made an
            // internal copy using our factory — that copy lives in the channel
            // and is the transport's responsibility. We verify our buffer was freed.
            factory.assertLiveCount(1) // only the transport's internal copy

            stream.close()
            serverSide.close()
        }
}
