package com.ditchoom.quic.quiche

import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.pool.BufferPool
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What `BufferPool.io` promises its callers: the requested limit, native memory, reuse, any-thread free. */
class NetworkBufferFactoryTests {
    private val factory = BufferPool.io

    @Test
    fun aBufferHasTheRequestedLimitAndNativeMemory() {
        for (size in intArrayOf(0, 1, 11, 64, 65, 1350, 2048, 4097, 65_536, 65_537, 200_000)) {
            val buffer = factory.allocate(size.bytes)
            assertEquals(0, buffer.position(), "position for $size")
            assertTrue(buffer.limit() >= size, "limit for $size")
            assertTrue(buffer.capacity >= size, "capacity for $size")
            assertNotNull(buffer.nativeMemoryAccess, "native memory for $size")
            buffer.freeNativeMemory()
        }
    }

    @Test
    fun aFreedBufferIsReusedAndComesBackWithPositionAndLimitReset() {
        val first = factory.allocate(1350.bytes)
        val address = first.nativeMemoryAccess!!.nativeAddress
        first.writeInt(7)
        first.resetForRead()
        first.freeNativeMemory()
        val second = factory.allocate(1500.bytes)
        assertEquals(address, second.nativeMemoryAccess!!.nativeAddress)
        assertEquals(0, second.position())
        assertEquals(second.capacity, second.limit())
        second.freeNativeMemory()
    }

    @Test
    fun aFreedBufferFailsFastInsteadOfAliasingItsNextOwner() {
        val buffer = factory.allocate(64.bytes)
        buffer.freeNativeMemory()
        assertFailsWith<IllegalStateException> { buffer.writeInt(1) }
    }

    @Test
    fun aBufferFreedTwiceIsReturnedOnce() {
        val buffer = factory.allocate(256.bytes)
        buffer.freeNativeMemory()
        buffer.freeNativeMemory()
        val a = factory.allocate(256.bytes)
        val b = factory.allocate(256.bytes)
        assertTrue(a.nativeMemoryAccess!!.nativeAddress != b.nativeMemoryAccess!!.nativeAddress)
        a.freeNativeMemory()
        b.freeNativeMemory()
    }

    @Test
    fun aLittleEndianRequestKeepsItsByteOrder() {
        val buffer = factory.allocate(8.bytes, ByteOrder.LITTLE_ENDIAN)
        assertEquals(ByteOrder.LITTLE_ENDIAN, buffer.byteOrder)
        buffer.freeNativeMemory()
    }

    /**
     * Owners hold many buffers at once, so one handed out twice carries another's stamp whatever the scheduler does. No owner yields inside
     * the loop: beside other work of the machine each yield can cost a time slice, and there are thousands. However the test ends, its threads do too.
     */
    @Test
    fun aBufferFreedOnAnotherThreadIsReturnedAndNeverHandedOutTwice() {
        val sizes = intArrayOf(64, 1350, 4096, 65_536)
        val owners = Executors.newFixedThreadPool(OWNERS)
        val freeing = Executors.newFixedThreadPool(OWNERS)
        try {
            val owning =
                List(OWNERS) { id ->
                    owners.submit {
                        repeat(BATCHES) { batch ->
                            val stamps = List(HELD) { ((id * BATCHES + batch) * HELD + it).toLong() }
                            val held =
                                stamps.map { stamp ->
                                    factory.allocate(sizes[(stamp % sizes.size).toInt()].bytes).apply { writeLong(stamp) }
                                }
                            held.forEach { it.resetForRead() }
                            assertEquals(stamps, held.map { it.readLong() }, "another owner wrote into a live buffer")
                            freeing.submit { held.forEach { it.freeNativeMemory() } }.get()
                        }
                    }
                }
            owning.forEach { it.get(120, TimeUnit.SECONDS) }
        } finally {
            owners.shutdownNow()
            freeing.shutdownNow()
        }
    }

    private companion object {
        const val OWNERS = 4
        const val HELD = 32
        const val BATCHES = 625
    }
}
