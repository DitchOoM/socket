package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.testkit.wroteBytes
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.assertFailsWithFailure
import com.ditchoom.transport.readBuffer
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class MockSocketTests {
    @Test
    fun mockReadReturnsEnqueuedData() =
        runTest {
            val mock = MockTcpClientConnection(TransportConfig.Default.leaked().withConnectTimeout(1.seconds))
            mock.open(Dial("localhost", 80))

            val expected = BufferFactory.Default.allocate(3.bytes)
            expected.writeByte(1)
            expected.writeByte(2)
            expected.writeByte(3)
            expected.resetForRead()
            mock.enqueueRead(expected)

            val result = mock.readBuffer(1.seconds)
            assertEquals(3, result.remaining())
            assertEquals(1.toByte(), result.readByte())
            assertEquals(2.toByte(), result.readByte())
            assertEquals(3.toByte(), result.readByte())
        }

    @Test
    fun mockWriteRecordsData() =
        runTest {
            val mock = MockTcpClientConnection(TransportConfig.Default.leaked().withConnectTimeout(1.seconds))
            mock.open(Dial("localhost", 80))

            val buffer = BufferFactory.Default.allocate(2.bytes)
            buffer.writeByte(42)
            buffer.writeByte(43)
            buffer.resetForRead()

            val written = mock.writeAvailable(buffer, 1.seconds).wroteBytes()
            assertEquals(2, written)
            mock.verifyWriteCount(1)

            val recorded = mock.writtenBuffers[0]
            recorded.position(0)
            assertEquals(42.toByte(), recorded.readByte())
            assertEquals(43.toByte(), recorded.readByte())
        }

    @Test
    fun mockReadAfterCloseThrows() =
        runTest {
            val mock = MockTcpClientConnection(TransportConfig.Default.leaked().withConnectTimeout(1.seconds))
            mock.open(Dial("localhost", 80))
            mock.close()

            assertFalse(mock.isOpen)
            assertFailsWithFailure<TransportFailure.Closed> {
                mock.readBuffer(1.seconds)
            }
        }

    @Test
    fun mockReadErrorPropagates() =
        runTest {
            val mock = MockTcpClientConnection(TransportConfig.Default.leaked().withConnectTimeout(1.seconds))
            mock.open(Dial("localhost", 80))

            mock.enqueueReadError(
                TransportException(IoFault.Unmapped(SocketOperation.Read, PlatformCode.Errno(5), PlatformDetail.Text("test error"))),
            )

            assertFailsWith<TransportException> {
                mock.readBuffer(1.seconds)
            }
        }

    @Test
    fun mockDisconnectInterruptsRead() =
        runTest {
            val mock = MockTcpClientConnection(TransportConfig.Default.leaked().withConnectTimeout(1.seconds))
            mock.open(Dial("localhost", 80))

            mock.simulateDisconnect()
            assertFalse(mock.isOpen)

            assertFailsWithFailure<TransportFailure.Closed> {
                mock.readBuffer(1.seconds)
            }
        }

    @Test
    fun mockReadBytesConvenience() =
        runTest {
            val mock = MockTcpClientConnection(TransportConfig.Default.leaked().withConnectTimeout(1.seconds))
            mock.open(Dial("localhost", 80))

            mock.enqueueReadBytes(10, 20, 30)

            val result = mock.readBuffer(1.seconds)
            assertEquals(3, result.remaining())
            assertEquals(10.toByte(), result.readByte())
            assertEquals(20.toByte(), result.readByte())
            assertEquals(30.toByte(), result.readByte())
        }

    @Test
    fun mockVerifyOpened() =
        runTest {
            val mock = MockTcpClientConnection(TransportConfig.Default.leaked().withConnectTimeout(1.seconds))
            assertFalse(mock.openCalled)

            mock.open(Dial("localhost", 80))
            mock.verifyOpened()
            assertTrue(mock.isOpen)
        }
}
