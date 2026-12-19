@file:OptIn(InternalSocketApi::class, InternalBufferApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.leakkit.leaked
import com.ditchoom.tcp.ReadBufferSource
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.testshared.FixtureBuffers
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A read source over a factory that frees by hand: every buffer it took is given back to that factory exactly once, also one
 * that comes back after the connection's end.
 */
class ReadBufferSourceGiveBackTest {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private class HandFreedFactory(
        private val real: BufferFactory = FixtureBuffers,
    ) : BufferFactory {
        private val made = AtomicInt(0)
        private val freed = AtomicInt(0)
        private val freedAgain = AtomicInt(0)

        /** Buffers taken from the factory and not freed yet. */
        val outstanding: Int get() = made.load() - freed.load()

        /** Buffers freed a second time. */
        val doubleFrees: Int get() = freedAgain.load()

        override val allocatesNativeMemory: Boolean get() = real.allocatesNativeMemory

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            made.fetchAndIncrement()
            return Counted(real.allocate(size, byteOrder))
        }

        override fun wrap(
            array: ByteArray,
            byteOrder: ByteOrder,
        ): PlatformBuffer = real.wrap(array, byteOrder)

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

    private fun sourceOver(factory: HandFreedFactory) =
        ReadBufferSource(TcpConfig.client(TransportConfig.Default.leaked().withBufferFactory(factory)))

    @Test
    fun aBufferGivenBackAfterTheCloseGoesToTheFactoryOnce() {
        val factory = HandFreedFactory()
        val source = sourceOver(factory)
        val read = source.acquire(64.bytes)
        source.close()
        source.giveBack(read)
        assertEquals(0, factory.outstanding, "the read's buffer was left in the closed pool")
        assertEquals(0, factory.doubleFrees)
    }

    @Test
    fun aBufferGivenBackWhileOpenIsKeptAndFreedByTheClose() {
        val factory = HandFreedFactory()
        val source = sourceOver(factory)
        source.giveBack(source.acquire(64.bytes))
        assertEquals(1, factory.outstanding, "an open source reuses what it was given back")
        source.close()
        assertEquals(0, factory.outstanding)
        assertEquals(0, factory.doubleFrees)
    }

    @Test
    fun everyBufferOfAConnectionComesBackWhicheverWayItEnds() {
        val factory = HandFreedFactory()
        val source = sourceOver(factory)
        val first = source.acquire(64.bytes)
        val second = source.acquire(64.bytes)
        val raw = source.takeRaw(64.bytes)
        source.giveBack(first)
        source.close()
        source.giveBack(second)
        source.giveBackRaw(raw)
        assertEquals(0, factory.outstanding)
        assertEquals(0, factory.doubleFrees)
    }
}
