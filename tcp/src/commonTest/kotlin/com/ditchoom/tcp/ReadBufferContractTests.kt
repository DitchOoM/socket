package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readBuffer
import com.ditchoom.transport.readInto
import com.ditchoom.transport.readString
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies the buffer contract: read() returns buffers in read-ready mode
 * (position = 0, limit = bytesRead). No caller should need to call resetForRead().
 *
 * These tests exist to prevent regressions on the double-flip bug where
 * resetForRead() was called on already-flipped buffers, zeroing all data.
 */
class ReadBufferContractTests {
    private val testData = "Hello, World!"

    private fun mockWithData(): MockTcpClientConnection {
        val mock = MockTcpClientConnection(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
        val buf = BufferFactory.Default.allocate(64.bytes)
        buf.writeText(testData)
        buf.resetForRead()
        mock.enqueueRead(buf)
        return mock
    }

    // ── read(timeout) contract ──

    @Test
    fun readReturnsBufferInReadReadyMode() =
        runTest {
            val mock = mockWithData()
            mock.open(Dial("test", 80))

            val buffer = mock.readBuffer(5.seconds)
            assertEquals(0, buffer.position(), "Buffer position should be 0 (read-ready)")
            assertTrue(buffer.remaining() > 0, "Buffer should have readable data")
        }

    @Test
    fun readBufferContainsCorrectData() =
        runTest {
            val mock = mockWithData()
            mock.open(Dial("test", 80))

            val buffer = mock.readBuffer(5.seconds)
            val str = buffer.readText(buffer.remaining())
            assertEquals(testData, str)
        }

    // ── readString() must not double-flip ──

    @Test
    fun readStringReturnsActualData() =
        runTest {
            val mock = mockWithData()
            mock.open(Dial("test", 80))

            val str = mock.readString()
            assertEquals(testData, str, "readString() must return data without double-flip")
        }

    @Test
    fun readStringNeverReturnsEmptyForNonEmptyBuffer() =
        runTest {
            val mock = mockWithData()
            mock.open(Dial("test", 80))

            val str = mock.readString()
            assertTrue(str.isNotEmpty(), "readString() must never return empty when data was sent")
        }

    // ── read(buffer, timeout) must not double-flip ──

    @Test
    fun readIntoBufferCopiesCorrectData() =
        runTest {
            val mock = mockWithData()
            mock.open(Dial("test", 80))

            val dest = BufferFactory.Default.allocate(64.bytes)
            val bytesRead = mock.readInto(dest, 5.seconds)

            assertTrue(bytesRead > 0, "Should read bytes")
            assertEquals(testData.length, bytesRead)
            dest.resetForRead()
            val str = dest.readText(dest.remaining())
            assertEquals(testData, str, "read(buffer) must copy correct data")
        }

    // ── OwnedStream read() returns Data correctly ──

    @Test
    fun byteStreamReadReturnsReadableData() =
        runTest {
            val mock = mockWithData()
            mock.open(Dial("test", 80))

            val str =
                mock
                    .read(Deadline.Within(5.seconds)) {
                        assertEquals(testData.length, remaining, "The lent buffer should be read-ready")
                        readString()
                    }.orReturn { why -> fail("Should be Data result: $why") }
            assertEquals(testData, str)
        }

    // ── OwnedStream handles large reads without overflow ──

    @Test
    fun byteStreamLargeReadDoesNotOverflow() =
        runTest {
            val mock = MockTcpClientConnection(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            // 64KB payload — well above the 8KB defaultBufferSize
            val size = 65536
            val largeBuf = BufferFactory.Default.allocate(size.bytes)
            repeat(size) { largeBuf.writeByte((it % 256).toByte()) }
            largeBuf.resetForRead()
            mock.enqueueRead(largeBuf)
            mock.open(Dial("test", 80))

            val available =
                mock
                    .read(Deadline.Within(5.seconds)) {
                        val count = remaining
                        // Verify data integrity
                        repeat(count) { i ->
                            assertEquals((i % 256).toByte(), readByte(), "Byte mismatch at index $i")
                        }
                        count
                    }.orReturn { why -> fail("Should be Data result, not overflow: $why") }
            assertEquals(size, available, "All $size bytes should be available")
        }

    // ── Multi-read: ensure each read returns correct independent data ──

    @Test
    fun consecutiveReadsEachReturnCorrectData() =
        runTest {
            val mock = MockTcpClientConnection(TransportConfig.Default.leaked().withConnectTimeout(5.seconds))
            listOf("first", "second", "third").forEach { msg ->
                val buf = BufferFactory.Default.allocate(32.bytes)
                buf.writeText(msg)
                buf.resetForRead()
                mock.enqueueRead(buf)
            }
            mock.open(Dial("test", 80))

            assertEquals("first", mock.readString())
            assertEquals("second", mock.readString())
            assertEquals("third", mock.readString())
        }
}
