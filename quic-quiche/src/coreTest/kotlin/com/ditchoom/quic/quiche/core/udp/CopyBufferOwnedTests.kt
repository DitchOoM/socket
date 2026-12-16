package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What the callers that copy a range of one buffer into owned memory do: the bytes land at the caller's index whatever
 * position the owner was left at (a write by index leaves it anywhere), and nothing else changes. The copy is buffer's own
 * [com.ditchoom.buffer.WriteBuffer.write] of a range, so there is no second destination to disagree with the first.
 */
class CopyBufferOwnedTests {
    @Test
    fun aPastEndWriterPlacesHeapBytesAtItsPositionWhereverTheMemoryWasLeft() = pastEnd(BufferFactory.managed())

    @Test
    fun aPastEndWriterPlacesNativeBytesAtItsPositionWhereverTheMemoryWasLeft() = pastEnd(BufferPool.io)

    @Test
    fun aSlotCopyPlacesHeapBytesAtTheOffsetWhateverEarlierEncodingLeft() = slotCopy(BufferFactory.managed())

    @Test
    fun aSlotCopyPlacesNativeBytesAtTheOffsetWhateverEarlierEncodingLeft() = slotCopy(BufferPool.io)

    private fun pastEnd(sourceMemory: BufferFactory) {
        val source = sourceOf(sourceMemory)
        for (leftAt in listOf(0, INTO - 5, INTO, INTO + LENGTH + 3, SIZE)) {
            val owner = ownerOf()
            owner.position(leftAt)
            val writer = PastEndWriter(owner, SIZE)
            writer.position(INTO)
            owner.position(leftAt)
            writer.write(source, FROM, LENGTH)
            check(owner, "position left at $leftAt", before = 0)
            assertEquals(INTO + LENGTH, writer.position(), "the writer's position")
            assertEquals(0, source.position(), "the source is not moved")
            assertEquals(FROM + LENGTH, source.limit(), "the source's limit")
            owner.freeNativeMemory()
        }
        source.freeIfNeeded()
    }

    private fun slotCopy(sourceMemory: BufferFactory) {
        val source = sourceOf(sourceMemory)
        source.position(FROM)
        for (leftAt in listOf(0, INTO - 5, INTO + LENGTH + 3)) {
            val owner = ownerOf()
            val memory = (NativeBytes.of(owner) as Addressed.Native).bytes
            owner.position(leftAt)
            owner.setLimit(leftAt) // a flipped slot: an earlier encoder left the limit at its end
            memory.copyIn(source, LENGTH, INTO)
            check(owner, "slot left at $leftAt", before = SENTINEL)
            assertEquals(leftAt, owner.position(), "the owner's position")
            assertEquals(FROM, source.position(), "the source is not moved")
            owner.freeNativeMemory()
        }
        source.freeIfNeeded()
    }

    private fun check(
        owner: com.ditchoom.buffer.PlatformBuffer,
        label: String,
        before: Byte,
    ) {
        for (i in 0 until SIZE) {
            val expected =
                if (i in INTO until INTO + LENGTH) {
                    (FROM + i - INTO).toByte()
                } else if (i < INTO) {
                    before
                } else {
                    SENTINEL
                }
            assertEquals(expected, owner[i], "byte $i, $label")
        }
    }

    private fun ownerOf() = BufferPool.io.allocate(SIZE.bytes).also { for (i in 0 until SIZE) it[i] = SENTINEL }

    private fun sourceOf(memory: BufferFactory): ReadBuffer =
        memory.allocate((FROM + LENGTH).bytes).apply {
            repeat(FROM + LENGTH) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val SENTINEL: Byte = 0x55
        const val FROM = 7
        const val INTO = 21
        const val LENGTH = 300
        const val SIZE = 400
    }
}
