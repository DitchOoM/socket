package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.testkit.bufferOrNull
import com.ditchoom.io.writeFully
import com.ditchoom.quic.QuicError
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.delay
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * A read asks quiche for the stream's read chunk, whatever size the buffer factory's buffer is: a pooled factory hands
 * back a larger buffer than asked for whenever one is idle, and the read must not take that as the size to ask.
 */
class CoreFirstReadSizeTests {
    @Test
    fun aFirstReadWithEightyKibibytesQueuedAsksForTheInitialChunkEvenFromAnOversizedBuffer() =
        recordedBlocking {
            skipOnMissingNativeLib(CoreFirstReadSizeTests::class) {
                withEchoServer { port ->
                    val client = connectCore(port, factory = Oversized(BufferPool.io))
                    val stream = client.connection.openStream()
                    val payload = BufferFactory.Default.allocate(PAYLOAD.bytes)
                    repeat(PAYLOAD) { payload.writeByte(it.toByte()) }
                    payload.resetForRead()
                    stream.writeFully(payload, 10.seconds)
                    // Everything is echoed back and queued on the stream before the first read starts.
                    delay(1.seconds)
                    val first = stream.read(10.seconds)
                    val firstBytes = first.bufferOrNull() ?: fail("expected data: $first")
                    val got = firstBytes.remaining()
                    firstBytes.freeIfNeeded()
                    client.connection.close(QuicError.NoError)
                    assertTrue(got <= INITIAL_CHUNK, "the first read asked for $INITIAL_CHUNK bytes at most but got $got")
                }
            }
        }

    /** Every buffer is [BIG] bytes, as a pool with an idle larger buffer returns it. */
    private class Oversized(
        private val real: BufferFactory,
    ) : BufferFactory by real {
        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer = real.allocate((maxOf(size.toIntClamped(), BIG)).bytes, byteOrder)
    }

    private companion object {
        const val PAYLOAD = 80 * 1024
        const val INITIAL_CHUNK = 2_048
        const val BIG = 65_536
    }
}
