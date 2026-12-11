package com.ditchoom.quic.quiche.core.udp

import android.os.Debug
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A caller's heap bytes reach our memory on ART through the memory's own [HeapInto], or through the memory itself where
 * its one writer owns its position (a stream's send chunk): every byte lands where it was asked to, the caller's buffer
 * keeps its position and limit, and a copy allocates nothing.
 */
@RunWith(AndroidJUnit4::class)
class AndroidHeapCopyTests {
    @Test
    fun heapBytesLandAtTheirOffsetInDefaultMemory() = landsAtTheirOffset(BufferFactory.Default)

    @Test
    fun heapBytesLandAtTheirOffsetInDeterministicMemory() = landsAtTheirOffset(BufferFactory.deterministic())

    @Test
    fun aHeapCopyAllocatesNothing() {
        val memory = memoryOf(BufferFactory.Default)
        val into = heapIntoOf(memory.owner, memory.address)
        val source = sourceOf(MEMORY)
        for (length in LENGTHS) {
            repeat(WARM_UP) { NativeBytes.copyBuffer(source, length, memory.address + TO_OFFSET, into) }
            val rounds =
                LongArray(MEASURED_ROUNDS) {
                    counted { repeat(COPIES) { NativeBytes.copyBuffer(source, length, memory.address + TO_OFFSET, into) } }
                }
            assertEquals(0L, rounds.min(), "$COPIES copies of $length B, rounds ${rounds.joinToString()} B")
        }
        memory.free()
    }

    @Test
    fun heapBytesLandAtTheWritersPositionInMemoryItOwns() {
        val memory = memoryOf(BufferFactory.Default)
        val source = sourceOf(MEMORY)
        for (length in LENGTHS) {
            for (i in 0 until MEMORY step 4) memory.putInt(i, 0)
            memory.owner.position(TO_OFFSET)
            NativeBytes.copyBufferOwned(source, source.position(), length, memory.owner, memory.address + TO_OFFSET)
            assertEquals(FROM, source.position(), "the caller's position")
            assertEquals(source.capacity, source.limit(), "the caller's limit")
            for (i in 0 until length) {
                val expected = (FROM + i).toByte().toInt() and 0xFF
                if (memory.byteAt(TO_OFFSET + i) != expected) fail("byte $i of $length: ${memory.byteAt(TO_OFFSET + i)} != $expected")
            }
            assertEquals(0, memory.byteAt(TO_OFFSET + length), "the byte after $length copied")
        }
        memory.free()
    }

    @Test
    fun aHeapCopyIntoMemoryItsWriterOwnsAllocatesNothing() {
        val memory = memoryOf(BufferFactory.Default)
        val source = sourceOf(MEMORY)
        val owner = memory.owner
        for (length in LENGTHS) {
            val copy = {
                owner.position(TO_OFFSET)
                NativeBytes.copyBufferOwned(source, source.position(), length, owner, memory.address + TO_OFFSET)
            }
            repeat(WARM_UP) { copy() }
            val rounds = LongArray(MEASURED_ROUNDS) { counted { repeat(COPIES) { copy() } } }
            assertEquals(0L, rounds.min(), "$COPIES copies of $length B, rounds ${rounds.joinToString()} B")
        }
        memory.free()
    }

    private fun landsAtTheirOffset(factory: BufferFactory) {
        val memory = memoryOf(factory)
        val into = heapIntoOf(memory.owner, memory.address)
        val source = sourceOf(MEMORY)
        for (length in LENGTHS) {
            for (i in 0 until MEMORY step 4) memory.putInt(i, 0)
            NativeBytes.copyBuffer(source, length, memory.address + TO_OFFSET, into)
            assertEquals(FROM, source.position(), "the caller's position")
            assertEquals(source.capacity, source.limit(), "the caller's limit")
            for (i in 0 until length) {
                val expected = (FROM + i).toByte().toInt() and 0xFF
                if (memory.byteAt(TO_OFFSET + i) != expected) fail("byte $i of $length: ${memory.byteAt(TO_OFFSET + i)} != $expected")
            }
            assertEquals(0, memory.byteAt(TO_OFFSET + length), "the byte after $length copied")
        }
        memory.free()
    }

    private fun memoryOf(factory: BufferFactory): NativeBytes =
        when (val made = NativeBytes.of(factory.allocate(MEMORY.bytes))) {
            is Addressed.Native -> made.bytes
            is Addressed.NotAddressable -> fail("$factory made memory without an address")
        }

    private fun sourceOf(size: Int): PlatformBuffer =
        BufferFactory.managed().allocate(size.bytes).apply {
            for (i in 0 until size) writeByte(i.toByte())
            resetForRead()
            position(FROM)
            assertTrue(nativeMemoryAccess == null && managedMemoryAccess != null, "the source is a heap array without an address")
        }

    /** Bytes this thread allocated in [block]; the counter is first shown to count a known allocation. */
    @Suppress("DEPRECATION")
    private inline fun counted(block: () -> Unit): Long {
        Debug.resetThreadAllocCount()
        Debug.startAllocCounting()
        block()
        Debug.stopAllocCounting()
        return Debug.getThreadAllocSize().toLong()
    }

    @Test
    fun theAllocationCounterCountsAnAllocation() {
        var kept: Any = Unit
        val bytes = counted { kept = arrayOfNulls<Any>(KNOWN) }
        assertTrue(bytes >= KNOWN * 4L, "an array of $KNOWN references counted $bytes B ($kept)")
    }

    private companion object {
        const val MEMORY = 64 * 1024 + 64
        const val FROM = 3
        const val TO_OFFSET = 5
        val LENGTHS = intArrayOf(1, 64, 1200, 16 * 1024, 64 * 1024)
        const val WARM_UP = 1_000
        const val COPIES = 1_000
        const val MEASURED_ROUNDS = 8
        const val KNOWN = 1024
    }
}
