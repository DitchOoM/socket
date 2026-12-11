package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A datagram is encoded into a slot's memory, which an earlier datagram (or another connection, through a pooled
 * factory) filled. An encoder that moves past bytes it never writes must not send what the memory held.
 */
class PastEndWriterStaleBytesTests {
    private val stale = 0x5A.toByte()

    private fun dirty(): PlatformBuffer =
        BufferFactory.Default.allocate(64.bytes).apply {
            repeat(capacity) { writeByte(stale) }
            resetForWrite()
        }

    private fun writer(room: Int = 64) = PastEndWriter(dirty(), room) { BufferFactory.Default.allocate(it.bytes) }.also { it.restart(room) }

    /** What [PastEndWriter.flip] left to read. */
    private fun sent(into: PlatformBuffer): List<Byte> = List(into.remaining()) { into.readByte() }

    private fun zeros(count: Int) = List(count) { 0.toByte() }

    @Test
    fun aSeekForwardLeavesZeros() {
        val into = dirty()
        val writer = PastEndWriter(into, 64) { BufferFactory.Default.allocate(it.bytes) }.also { it.restart(64) }
        writer.writeByte(1)
        writer.position(writer.position() + 8)
        writer.writeByte(2)
        writer.flip()
        assertEquals(listOf<Byte>(1) + zeros(8) + 2.toByte(), sent(into))
    }

    @Test
    fun aSeekForwardThatIsTheEndSendsZeros() {
        val into = dirty()
        val writer = PastEndWriter(into, 64) { BufferFactory.Default.allocate(it.bytes) }.also { it.restart(64) }
        writer.writeByte(1)
        writer.position(6)
        writer.flip()
        assertEquals(listOf<Byte>(1) + zeros(5), sent(into))
    }

    @Test
    fun aByteSetPastTheEndLeavesZerosBetween() {
        val into = dirty()
        val writer = PastEndWriter(into, 64) { BufferFactory.Default.allocate(it.bytes) }.also { it.restart(64) }
        writer.writeByte(1)
        writer.set(5, 9.toByte())
        writer.position(6)
        writer.flip()
        assertEquals(listOf<Byte>(1) + zeros(4) + 9.toByte(), sent(into))
    }

    @Test
    fun aSeekBackAndForwardWithinWhatWasWrittenZerosNothing() {
        val into = dirty()
        val writer = PastEndWriter(into, 64) { BufferFactory.Default.allocate(it.bytes) }.also { it.restart(64) }
        repeat(6) { writer.writeByte(7) }
        writer.position(2)
        writer.writeByte(8)
        writer.position(6)
        writer.writeByte(9)
        writer.flip()
        assertEquals(listOf<Byte>(7, 7, 8, 7, 7, 7, 9), sent(into))
    }

    @Test
    fun aSeekPastTheRoomIsOnlyCounted() {
        val writer = writer(room = 8)
        writer.position(100)
        writer.writeByte(1)
        assertEquals(101, writer.needed())
    }
}
