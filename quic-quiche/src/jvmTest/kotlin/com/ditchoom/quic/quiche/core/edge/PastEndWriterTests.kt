package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeString
import com.ditchoom.quic.network
import com.ditchoom.quic.quiche.core.udp.PastEndWriter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What an encoder writes through a [PastEndWriter] is kept within its room and counted past it, with nothing thrown. */
class PastEndWriterTests {
    @Test
    fun aValueWithinTheRoomIsKeptAndABackPatchLands() {
        val into = BufferFactory.network().allocate(ROOM.bytes)
        val writer = PastEndWriter(into, ROOM) { BufferFactory.Default.allocate(it.bytes) }
        Framed.encode(writer, "héllo", com.ditchoom.buffer.codec.EncodeContext.Empty)
        assertEquals(8, writer.needed())
        writer.flip()
        assertEquals(Framed.bytesOf("héllo").toList(), List(into.remaining()) { into.readByte() })
    }

    @Test
    fun writesPastTheRoomAreCountedAndKeepNothingPastIt() {
        val into = BufferFactory.network().allocate(ROOM.bytes)
        val writer = PastEndWriter(into, ROOM) { BufferFactory.Default.allocate(it.bytes) }
        repeat(ROOM - 1) { writer.writeByte(1) }
        writer.writeInt(7)
        writer.writeLong(9)
        writer.writeString("abc")
        writer.writeBytes(ByteArray(5), 0, 5)
        assertEquals(ROOM - 1 + Int.SIZE_BYTES + Long.SIZE_BYTES + 3 + 5, writer.needed())
        assertEquals(writer.needed(), writer.position())
        assertTrue(writer.limit() >= ROOM + (1 shl 30), "a limit no value under the bound could reach")
    }

    @Test
    fun aValueEndsWhereTheEncoderLeftItOrWhereItsFurthestWriteReached() {
        val writer = PastEndWriter(BufferFactory.network().allocate(ROOM.bytes), ROOM) { BufferFactory.Default.allocate(it.bytes) }
        writer.position(ROOM + 3)
        assertEquals(ROOM + 3, writer.needed(), "a skip past the room")
        writer.writeByte(1)
        writer.position(0)
        assertEquals(ROOM + 4, writer.needed(), "a write past the room, then a seek back")
    }

    private companion object {
        const val ROOM = 16
    }
}
