package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Staging over a plain factory keeps idle buffers in a pool of its own until the link ends; after that it keeps none.
 * A write built on a link that has ended (its caller learns that only when the write fails) must go back to the factory too.
 */
class StagingCloseTests {
    /** The default factory's buffers, counting what is allocated and what is freed (a buffer's first free only). */
    private class CountingFactory : BufferFactory by BufferFactory.Default {
        val made = mutableListOf<Counted>()

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer = Counted(BufferFactory.Default.allocate(size, byteOrder)).also { made.add(it) }

        val outstanding: Int get() = made.count { it.frees == 0 }

        class Counted(
            private val inner: PlatformBuffer,
        ) : PlatformBuffer by inner {
            var frees = 0

            override fun freeNativeMemory() {
                frees++
                inner.freeNativeMemory()
            }
        }
    }

    @Test
    fun aWriteBuiltAfterTheLinkEndedGivesItsMemoryBackToTheFactory() {
        val factory = CountingFactory()
        val staging = Staging(factory)
        staging.close()
        val chain = staging.chain()
        chain.writeByte(1)
        chain.release()
        assertEquals(0, factory.outstanding, "buffers the factory made and nobody freed")
    }

    @Test
    fun aWriteBuiltWhileTheLinkIsOpenKeepsItsMemoryForTheNextAndTheEndFreesIt() {
        val factory = CountingFactory()
        val staging = Staging(factory)
        val chain = staging.chain()
        chain.writeByte(1)
        chain.release()
        assertEquals(1, factory.outstanding, "the pool keeps it for the next write")
        staging.close()
        assertEquals(0, factory.outstanding, "the end frees what the pool kept")
    }
}
