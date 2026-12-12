package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.quic.network
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A stream value's writer copies a range of another buffer across its links, and leaves that buffer where it was. */
class ChainWriterRangeTests {
    @Test
    fun aRangeOfNativeMemoryLandsAcrossLinksAndTheSourceIsNotMoved() = landsAcrossLinks(BufferFactory.Default)

    @Test
    fun aRangeOfHeapMemoryLandsAcrossLinksAndTheSourceIsNotMoved() = landsAcrossLinks(BufferFactory.managed())

    private fun landsAcrossLinks(sourceMemory: BufferFactory) {
        val source = sourceOf(sourceMemory)
        val writer = ChainWriter(ROOM, { BufferFactory.network().allocate(it.bytes) }, {})
        writer.begun().links.beginFresh(FIRST_LINK)
        writer.writeByte(HEAD)
        writer.writeRange(source, OFFSET, LENGTH)
        val needed = writer.needed()
        assertEquals(1 + LENGTH, needed)
        assertEquals(0, source.position(), "the source is not moved")
        val links = writer.links
        val written = ArrayList<Byte>()
        for (link in 0 until links.count()) {
            val chunk = links.chunkOf(link)
            for (i in 0 until links.bytesIn(link, needed)) written += chunk[links.startOf(link) + i]
        }
        assertTrue(links.count() > 2, "the range spans links: ${links.count()}")
        assertEquals(listOf(HEAD) + (OFFSET until OFFSET + LENGTH).map { it.toByte() }, written)
    }

    private fun sourceOf(memory: BufferFactory): ReadBuffer =
        memory.allocate((OFFSET + LENGTH).bytes).apply {
            repeat(OFFSET + LENGTH) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val HEAD: Byte = 0x7E
        const val FIRST_LINK = 16
        const val OFFSET = 3
        const val LENGTH = 1200
        const val ROOM = 4096
    }
}
