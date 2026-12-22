package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LentAfterScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Code that hands bytes to the platform (zlib, a hash, a cipher, a socket) finds the memory of a buffer through its wrappers, and refuses
 * or copies one that hides it: a WebSocket's compressed messages were lost on Apple that way. So what a lane lends a machine, a slice of
 * it, and what a decoder of a held frame gets all lead to the storage, and still say no once the lending is over.
 */
@OptIn(InternalIoApi::class, InternalBufferApi::class)
class LentBytesReachMemoryTests {
    private fun storage(factory: BufferFactory): PlatformBuffer {
        val b = factory.allocate(8.bytes)
        for (i in 0 until 8) b.writeByte(i.toByte())
        b.resetForRead()
        return b
    }

    /** [lent] shows its storage: the same memory, at the same position and limit. */
    private fun assertReaches(
        storage: ReadBuffer,
        lent: ReadBuffer,
    ) {
        assertTrue(lent.nativeMemoryAccess != null || lent.managedMemoryAccess != null, "opaque to the platform: ${lent::class}")
        assertEquals(storage.nativeMemoryAccess != null, lent.nativeMemoryAccess != null, "native memory is found when there is some")
        val found = lent.unwrapFully()
        assertEquals(lent.position() to lent.limit(), found.position() to found.limit())
        assertEquals((lent.position() until lent.limit()).map { lent[it] }, (found.position() until found.limit()).map { found[it] })
    }

    private val factories = listOf(BufferFactory.Default, BufferFactory.managed())

    @Test
    fun whatALaneLendsAMachine() {
        for (factory in factories) {
            val storage = storage(factory)
            val lent = LentBytes(Leases.stripe())
            lent.point(storage)
            storage.position(2)
            assertReaches(storage, lent)
            assertSame(storage.unwrapFully(), lent.unwrapFully())
            lent.end()
        }
    }

    @Test
    fun aSliceOfItUntilTheCallEnds() {
        for (factory in factories) {
            val storage = storage(factory)
            val lent = LentBytes(Leases.stripe())
            lent.point(storage)
            val slices = listOf(lent.slice(), lent.slice(3, 4), lent.slice().slice(1, 2))
            for (slice in slices) assertReaches(storage, slice)
            lent.end()
            for (slice in slices) {
                assertFailsWith<LentAfterScope> { slice.unwrapFully() }
                assertFailsWith<LentAfterScope> { slice.nativeMemoryAccess }
            }
        }
    }

    @Test
    fun whatADecoderOfAHeldFrameGets() {
        for (factory in factories) {
            val storage = storage(factory)
            val lease = Leases.lend(storage, Leases.stripe())
            val view = LentView(lease, storage)
            assertReaches(storage, view)
            Leases.end(lease)
            assertFailsWith<LentAfterScope> { view.nativeMemoryAccess }
        }
    }
}
