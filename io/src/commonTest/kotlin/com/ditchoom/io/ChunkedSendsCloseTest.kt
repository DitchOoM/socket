@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, InternalIoApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.WriteRoute
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration

/** The memory a link's sends kept for reuse goes back to the factory it came from when the link is closed. */
class ChunkedSendsCloseTest {
    private class HandFreedFactory : BufferFactory {
        private val made = AtomicInt(0)
        private val freed = AtomicInt(0)
        private val freedAgain = AtomicInt(0)

        val outstanding: Int get() = made.load() - freed.load()
        val doubleFrees: Int get() = freedAgain.load()

        override val allocatesNativeMemory: Boolean get() = BufferFactory.Default.allocatesNativeMemory

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            made.fetchAndIncrement()
            return Counted(BufferFactory.Default.allocate(size, byteOrder))
        }

        override fun wrap(
            array: ByteArray,
            byteOrder: ByteOrder,
        ): PlatformBuffer = BufferFactory.Default.wrap(array, byteOrder)

        private inner class Counted(
            private val inner: PlatformBuffer,
        ) : PlatformBuffer by inner,
            BufferWrapper {
            private val gone = AtomicInt(0)

            override fun wrapped(): PlatformBuffer = inner

            override fun freeNativeMemory() {
                if (gone.fetchAndIncrement() > 0) {
                    freedAgain.fetchAndIncrement()
                    return
                }
                freed.fetchAndIncrement()
                inner.freeNativeMemory()
            }
        }
    }

    private object NoRoute : WriteRoute {
        override fun now(bytes: ReadBuffer): Any = NotNow

        override suspend fun write(
            bytes: ReadBuffer,
            deadline: Duration,
        ) = Unit

        override suspend fun writeGroup(
            buffers: List<ReadBuffer>,
            deadline: Duration,
        ) = Unit
    }

    private val encoder =
        object : Encoder<Int> {
            override fun wireSize(
                value: Int,
                context: EncodeContext,
            ): WireSize = WireSize.exact(16.bytes)

            override fun encode(
                buffer: com.ditchoom.buffer.WriteBuffer,
                value: Int,
                context: EncodeContext,
            ) {
                buffer.writeInt(value)
            }
        }

    @Test
    fun theMemoryAnEncodedSendUsedGoesBackToTheFactoryAtTheClose() {
        val factory = HandFreedFactory()
        val sends = ChunkedSends(NoRoute, ThrownFailures { throw it }, { factory })
        val encoded = sends.valueNow(7, encoder) as PlatformBuffer
        sends.sendDone(encoded)
        sends.close()
        assertEquals(0, factory.outstanding, "the sends' staging kept memory after the close")
        assertEquals(0, factory.doubleFrees)
    }

    @Test
    fun aSendThatEndsAfterTheCloseGivesItsMemoryToTheFactoryOnce() {
        val factory = HandFreedFactory()
        val sends = ChunkedSends(NoRoute, ThrownFailures { throw it }, { factory })
        val encoded = sends.valueNow(7, encoder) as PlatformBuffer
        sends.close()
        sends.sendDone(encoded)
        assertEquals(0, factory.outstanding)
        assertEquals(0, factory.doubleFrees)
    }

    @Test
    fun aLinkThatNeverSentHasNothingToGiveBack() {
        val factory = HandFreedFactory()
        ChunkedSends(NoRoute, ThrownFailures { throw it }, { factory }).close()
        assertEquals(0, factory.outstanding)
    }
}
