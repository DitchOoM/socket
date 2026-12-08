package com.ditchoom.socket.quic.core.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A stream value is encoded into pool memory that another connection used. An encoder that moves past bytes it never
 * writes (a seek forward, a byte set past the end) must not send what the memory held before: the gap goes out as zeros.
 */
class ChainWriterStaleBytesTests {
    private val stale = 0x5A.toByte()

    private fun dirty(size: Int): PlatformBuffer =
        BufferFactory.Default.allocate(size).apply {
            repeat(capacity) { writeByte(stale) }
            resetForWrite()
        }

    private fun sent(writer: ChainWriter): List<Byte> {
        val needed = writer.needed()
        val links = writer.links
        val out = ArrayList<Byte>()
        for (link in 0 until links.count()) {
            for (i in 0 until links.bytesIn(link, needed)) out += links.chunkOf(link)[links.startOf(link) + i]
        }
        return out
    }

    @Test
    fun aSeekForwardLeavesZerosNotTheMemorysOldBytes() {
        val writer = ChainWriter(1_024, { dirty(maxOf(it, 64)) }, {})
        writer.begun().links.beginFresh(16)
        writer.writeByte(1)
        writer.position(writer.position() + 8)
        writer.writeByte(2)
        assertEquals(listOf<Byte>(1, 0, 0, 0, 0, 0, 0, 0, 0, 2), sent(writer))
    }

    @Test
    fun aByteSetPastTheEndLeavesZerosBetween() {
        val writer = ChainWriter(1_024, { dirty(maxOf(it, 64)) }, {})
        writer.begun().links.beginFresh(16)
        writer.writeByte(1)
        writer.set(5, 9.toByte())
        assertEquals(listOf<Byte>(1, 0, 0, 0, 0, 9), sent(writer))
    }

    @Test
    fun aSeekOverALinkBoundaryZerosEveryLinkItCrosses() {
        val writer = ChainWriter(1_024, { dirty(32) }, {})
        writer.begun().links.beginFresh(16)
        writer.position(100)
        writer.writeByte(3)
        assertEquals(List(100) { 0.toByte() } + 3.toByte(), sent(writer))
    }

    @Test
    fun aSeekBackAndForwardWithinWhatWasWrittenZerosNothing() {
        val writer = ChainWriter(1_024, { dirty(maxOf(it, 64)) }, {})
        writer.begun().links.beginFresh(16)
        repeat(6) { writer.writeByte(7) }
        writer.position(2)
        writer.writeByte(8)
        writer.position(6)
        writer.writeByte(9)
        assertEquals(listOf<Byte>(7, 7, 8, 7, 7, 7, 9), sent(writer))
    }
}
