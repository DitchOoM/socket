package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.io.testkit.isPeerFinished
import com.ditchoom.io.testkit.wroteBytes
import com.ditchoom.leakkit.leaked
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.read
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.TransportConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class QuicByteStreamTests {
    private fun createStream(): Pair<QuicByteStream, com.ditchoom.quic.quiche.OwnedStream> {
        val (clientSide, serverSide) =
            MemoryByteStreams.createPair(
                TransportConfig.Default.leaked().withBufferFactory(BufferFactory.Default),
            )
        val stream = QuicByteStream(QuicStreamId(0), clientSide)
        return stream to serverSide
    }

    // --- Read path ---

    @Test
    fun read_returnsData_whenDataAvailable() =
        recordedTest {
            val (stream, server) = createStream()
            val buf = BufferFactory.Default.allocate(5.bytes)
            buf.writeBytes("hello".encodeToByteArray())
            buf.resetForRead()
            server.writeAvailable(buf)

            val result = stream.read(5.seconds)
            assertIs<ReadBuffer>(result.bufferOrNull())
        }

    @Test
    fun read_returnsEnd_whenPeerCloses() =
        recordedTest {
            val (stream, server) = createStream()
            server.close()

            val result = stream.read(5.seconds)
            assertTrue(result.isPeerFinished())
        }

    @Test
    fun read_afterClose_throwsIllegalState() =
        recordedTest {
            val (stream, _) = createStream()
            stream.close()

            assertFailsWith<IllegalStateException> {
                stream.read(5.seconds)
            }
        }

    // --- Write path ---

    @Test
    fun write_sendsData_whenStreamOpen() =
        recordedTest {
            val (stream, server) = createStream()
            val buf = BufferFactory.Default.allocate(5.bytes)
            buf.writeBytes("hello".encodeToByteArray())
            buf.resetForRead()

            val written = stream.writeAvailable(buf, 5.seconds)
            assertEquals(5, written.wroteBytes())

            val result = server.read(5.seconds)
            assertIs<ReadBuffer>(result.bufferOrNull())
        }

    @Test
    fun write_afterClose_throwsIllegalState() =
        recordedTest {
            val (stream, _) = createStream()
            stream.close()

            val buf = BufferFactory.Default.allocate(5.bytes)
            buf.writeBytes("hello".encodeToByteArray())
            buf.resetForRead()

            assertFailsWith<IllegalStateException> {
                stream.writeAvailable(buf, 5.seconds)
            }
        }

    @Test
    fun writeGathered_afterClose_throwsIllegalState() =
        recordedTest {
            val (stream, _) = createStream()
            stream.close()

            val buf = BufferFactory.Default.allocate(1.bytes)
            buf.writeByte(0x42)
            buf.resetForRead()

            assertFailsWith<IllegalStateException> {
                stream.writeGathered(listOf(buf), 5.seconds)
            }
        }

    // --- Lifecycle ---

    @Test
    fun isOpen_trueWhenOpen() =
        recordedTest {
            val (stream, _) = createStream()
            assertTrue(stream.isOpen)
        }

    @Test
    fun isOpen_falseAfterClose() =
        recordedTest {
            val (stream, _) = createStream()
            stream.close()
            assertFalse(stream.isOpen)
        }

    @Test
    fun close_isIdempotent() =
        recordedTest {
            val (stream, _) = createStream()
            stream.close()
            stream.close() // should not throw
            assertFalse(stream.isOpen)
        }

    @Test
    fun streamId_isAccessible() {
        val (stream, _) = createStream()
        assertEquals(QuicStreamId(0), stream.streamId)
    }
}
