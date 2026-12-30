package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.http.HeadLimits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A server decodes a section over its list size to the end, for the table's sake: that work has a bound of its own. */
@OptIn(InternalBufferApi::class)
class HpackDroppedSectionTest {
    private var octetsRead = 0L

    private inner class Counted(
        private val inner: PlatformBuffer,
    ) : PlatformBuffer by inner {
        override fun get(index: Int): Byte {
            octetsRead++
            return inner[index]
        }
    }

    private inner class Counting(
        private val real: BufferFactory,
    ) : BufferFactory by real {
        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer = Counted(real.allocate(size, byteOrder))
    }

    private val limits = HeadLimits.Default
    private val listLimit = limits.maxHeadBytes.inWholeBytes

    /** One entry of 4000 octets, then [again] in one block until it is [octets] long. */
    private fun read(
        again: ByteArray,
        octets: Int,
    ): Int {
        val decoder = HpackDecoder(4096, limits, Counting(BufferFactory.managed()), Owed.Yes)
        val name = "n".repeat(4000)
        // Literal with incremental indexing, a new name of 4000 octets (7-bit prefix: 127, then 3873), an empty value.
        val head = bytes(0x40, 0x7F, (3873 and 0x7F) or 0x80, 3873 ushr 7) + name.encodeToByteArray() + bytes(0)
        val times = (octets - head.size) / again.size
        val block = ByteArray(head.size + times * again.size)
        head.copyInto(block)
        for (i in 0 until times) again.copyInto(block, head.size + i * again.size)
        val answer = decoder.decode(buffer(block), 0, block.size, HpackDecoder.REQUEST)
        decoder.release()
        return answer
    }

    private fun assertBounded(again: ByteArray) {
        val answer = read(again, 4 * listLimit.toInt())
        assertTrue(octetsRead <= 64 * listLimit, "$octetsRead octets were read for a block of ${4 * listLimit}")
        assertEquals(HpackDecoder.OVERRUN, answer)
    }

    @Test
    fun namesOfTheTableWithoutIndexing() = assertBounded(bytes(0x0F, 0x2F, 0))

    @Test
    fun namesOfTheTableWithIndexing() = assertBounded(bytes(0x7E, 0))
}
