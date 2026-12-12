package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.quic.network
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A copy into owned memory has one destination, an index; the owner's position is no input. So a position left anywhere
 * (as a write by index leaves it) cannot move where the bytes land, on any platform.
 */
class CopyBufferOwnedTests {
    @Test
    fun heapBytesLandAtTheIndexWhateverThePositionWas() = landsAtTheIndex(BufferFactory.managed())

    @Test
    fun nativeBytesLandAtTheIndexWhateverThePositionWas() = landsAtTheIndex(BufferFactory.Default)

    private fun landsAtTheIndex(sourceMemory: BufferFactory) {
        val source = sourceOf(sourceMemory)
        for (leftAt in listOf(0, INTO - 5, INTO, INTO + LENGTH + 3, SIZE)) {
            val owner = BufferFactory.network().allocate(SIZE.bytes)
            for (i in 0 until SIZE) owner[i] = SENTINEL
            owner.position(leftAt)
            assertEquals(true, NativeBytes.copyBufferOwned(source, FROM, LENGTH, owner, INTO), "owner is native")
            for (i in 0 until SIZE) {
                val expected = if (i in INTO until INTO + LENGTH) (FROM + i - INTO).toByte() else SENTINEL
                assertEquals(expected, owner[i], "byte $i with the position left at $leftAt")
            }
            assertEquals(INTO + LENGTH, owner.position(), "the position ends where the copy does, left at $leftAt")
            assertEquals(0, source.position(), "the source is not moved")
            assertEquals(FROM + LENGTH, source.limit(), "the source's limit")
        }
    }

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
