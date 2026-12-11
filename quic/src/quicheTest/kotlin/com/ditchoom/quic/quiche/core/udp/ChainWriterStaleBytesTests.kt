package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.buffer.writeString
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A stream value is encoded into pool memory that another connection used. An encoder that moves past bytes it never
 * writes (a seek forward, a byte set past the end) must not send what the memory held before: the gap goes out as zeros.
 */
class ChainWriterStaleBytesTests {
    private val stale = 0x5A.toByte()

    private fun dirty(size: Int): PlatformBuffer =
        BufferFactory.Default.allocate(size.bytes).apply {
            repeat(capacity) { writeByte(stale) }
            resetForWrite()
        }

    private fun writer(link: Int = 64) = ChainWriter(1_024, { dirty(maxOf(it, link)) }, {}).also { it.begun().links.beginFresh(16) }

    private fun sent(writer: ChainWriter): List<Byte> {
        val needed = writer.needed()
        val links = writer.links
        val out = ArrayList<Byte>()
        for (link in 0 until links.count()) {
            for (i in 0 until links.bytesIn(link, needed)) out += links.chunkOf(link)[links.startOf(link) + i]
        }
        return out
    }

    private fun zeros(count: Int) = List(count) { 0.toByte() }

    @Test
    fun aSeekForwardLeavesZerosNotTheMemorysOldBytes() {
        val writer = writer()
        writer.writeByte(1)
        writer.position(writer.position() + 8)
        writer.writeByte(2)
        assertEquals(listOf<Byte>(1) + zeros(8) + 2.toByte(), sent(writer))
    }

    @Test
    fun aSeekForwardThatIsTheEndSendsZeros() {
        val writer = writer()
        writer.writeByte(1)
        writer.position(6)
        assertEquals(listOf<Byte>(1) + zeros(5), sent(writer))
    }

    @Test
    fun aByteSetPastTheEndLeavesZerosBetween() {
        val writer = writer()
        writer.writeByte(1)
        writer.set(5, 9.toByte())
        assertEquals(listOf<Byte>(1) + zeros(4) + 9.toByte(), sent(writer))
    }

    @Test
    fun everyAbsoluteSetOverloadPastTheEndLeavesZerosBetween() {
        val writer = writer()
        writer.set(4, 0x0102.toShort())
        writer.set(8, 0x03040506)
        writer.set(14, 0x0708090A0B0C0D0EL)
        assertEquals(
            zeros(4) + listOf<Byte>(1, 2) + zeros(2) + listOf<Byte>(3, 4, 5, 6) + zeros(2) + listOf<Byte>(7, 8, 9, 10, 11, 12, 13, 14),
            sent(writer),
        )
    }

    @Test
    fun aSeekOverALinkBoundaryZerosEveryLinkItCrosses() {
        val writer = ChainWriter(1_024, { dirty(32) }, {}).also { it.begun().links.beginFresh(16) }
        writer.position(100)
        writer.writeByte(3)
        assertEquals(zeros(100) + 3.toByte(), sent(writer))
    }

    @Test
    fun aValueSpanningLinksAfterASeekIsWhole() {
        val writer = ChainWriter(1_024, { dirty(32) }, {}).also { it.begun().links.beginFresh(16) }
        writer.position(30)
        writer.writeLong(0x0102030405060708L)
        assertEquals(zeros(30) + listOf<Byte>(1, 2, 3, 4, 5, 6, 7, 8), sent(writer))
    }

    @Test
    fun aSeekBackAndForwardWithinWhatWasWrittenZerosNothing() {
        val writer = writer()
        repeat(6) { writer.writeByte(7) }
        writer.position(2)
        writer.writeByte(8)
        writer.position(6)
        writer.writeByte(9)
        assertEquals(listOf<Byte>(7, 7, 8, 7, 7, 7, 9), sent(writer))
    }

    @Test
    fun aSeekBackThenFurtherForwardZerosOnlyWhatWasNeverWritten() {
        val writer = writer()
        repeat(4) { writer.writeByte(7) }
        writer.position(1)
        writer.position(9)
        writer.writeByte(9)
        assertEquals(listOf<Byte>(7, 7, 7, 7) + zeros(5) + 9.toByte(), sent(writer))
    }

    @Test
    fun aLengthReservedThenPatchedIsTheOrdinaryShape() {
        val writer = writer()
        writer.position(4)
        repeat(3) { writer.writeByte(5) }
        writer.set(0, 3)
        assertEquals(listOf<Byte>(0, 0, 0, 3, 5, 5, 5), sent(writer))
    }

    @Test
    fun aWriteRangeAfterASeekLeavesZerosBefore() {
        val writer = writer()
        val source =
            BufferFactory.Default.allocate(4.bytes).apply {
                repeat(4) { writeByte(8) }
                resetForRead()
            }
        writer.position(5)
        writer.writeRange(source, 0, 4)
        assertEquals(zeros(5) + listOf<Byte>(8, 8, 8, 8), sent(writer))
    }

    @Test
    fun aStringWrittenAfterASeekLeavesZerosBefore() {
        val writer = writer()
        writer.position(3)
        writer.writeString("hé")
        assertEquals(zeros(3) + listOf<Byte>('h'.code.toByte(), 0xC3.toByte(), 0xA9.toByte()), sent(writer))
    }

    @Test
    fun aValuePastTheMostIsOnlyCounted() {
        val writer = ChainWriter(16, { dirty(maxOf(it, 8)) }, {}).also { it.begun().links.beginFresh(16) }
        writer.position(100)
        writer.writeByte(1)
        assertEquals(101, writer.needed())
    }

    @Test
    fun anEncoderThatThrewAfterASeekLeavesTheNextValueClean() {
        val writer = writer()
        assertFailsWith<IllegalStateException> {
            writer.writeByte(1)
            writer.position(20)
            writer.writeByte(2)
            error("encoder failed")
        }
        writer.begun()
        writer.position(3)
        writer.writeByte(4)
        assertEquals(zeros(3) + 4.toByte(), sent(writer))
    }
}
