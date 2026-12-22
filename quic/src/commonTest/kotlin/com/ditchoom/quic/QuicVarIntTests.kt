// Third-party notice: THIRD_PARTY_NOTICES/ietf-rfc.md
// Copied by hand from the IETF RFC code components named here: RFC 9000 Appendix A.1 (variable-length integer decoding examples).
// Code components of an RFC are under the Revised BSD licence (IETF Trust Legal Provisions s.4); the RFC text around them is not copied.
package com.ditchoom.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferUnderflowException
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class QuicVarIntTests {
    private fun bufferOf(vararg bytes: Int): PlatformBuffer {
        val buf = BufferFactory.Default.allocate(bytes.size.coerceAtLeast(1).bytes)
        for (b in bytes) buf.writeByte(b.toByte())
        buf.resetForRead()
        return buf
    }

    private fun encoded(value: Long): List<Int> {
        val buf = BufferFactory.Default.allocate(QuicVarInt.MAX_BYTES.bytes)
        QuicVarInt.write(buf, value)
        buf.resetForRead()
        return List(buf.remaining()) { buf.readByte().toInt() and 0xFF }
    }

    // RFC 9000 Appendix A.1 and the boundary of every width.
    private val golden: List<Pair<Long, List<Int>>> =
        listOf(
            0L to listOf(0x00),
            37L to listOf(0x25),
            63L to listOf(0x3f),
            64L to listOf(0x40, 0x40),
            15293L to listOf(0x7b, 0xbd),
            16383L to listOf(0x7f, 0xff),
            16384L to listOf(0x80, 0x00, 0x40, 0x00),
            494878333L to listOf(0x9d, 0x7f, 0x3e, 0x7d),
            1073741823L to listOf(0xbf, 0xff, 0xff, 0xff),
            1073741824L to listOf(0xc0, 0x00, 0x00, 0x00, 0x40, 0x00, 0x00, 0x00),
            151288809941952652L to listOf(0xc2, 0x19, 0x7c, 0x5e, 0xff, 0x14, 0xe8, 0x8c),
            QuicVarInt.MAX_VALUE to listOf(0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff),
        )

    @Test
    fun writeMatchesTheGoldenBytesAndReadReturnsTheValue() {
        for ((value, bytes) in golden) {
            assertEquals(bytes, encoded(value), "write $value")
            assertEquals(bytes.size, QuicVarInt.encodedSize(value), "size $value")
            val buf = bufferOf(*bytes.toIntArray())
            assertEquals(value, QuicVarInt.get(buf, 0), "get $value")
            assertEquals(0, buf.position(), "get does not move")
            assertEquals(value, QuicVarInt.read(buf), "read $value")
            assertEquals(bytes.size, buf.position(), "read moves past $value")
        }
    }

    @Test
    fun aNonMinimalEncodingIsAccepted() {
        assertEquals(37L, QuicVarInt.get(bufferOf(0x40, 0x25), 0))
        assertEquals(37L, QuicVarInt.get(bufferOf(0x80, 0x00, 0x00, 0x25), 0))
        assertEquals(37L, QuicVarInt.get(bufferOf(0xc0, 0, 0, 0, 0, 0, 0, 0x25), 0))
    }

    @Test
    fun readMovesPastTheBytesAVarIntTookEvenWhenNotMinimal() {
        val buf = bufferOf(0x40, 0x25, 0x80, 0x00, 0x00, 0x26, 0x07)
        assertEquals(37L, QuicVarInt.read(buf))
        assertEquals(2, buf.position())
        assertEquals(38L, QuicVarInt.read(buf))
        assertEquals(6, buf.position())
        assertEquals(7L, QuicVarInt.read(buf))
    }

    @Test
    fun lengthFromTheFirstByteIgnoresTheHighBitsOfAnInt() {
        assertEquals(1, QuicVarInt.lengthFromFirstByte(0x3f))
        assertEquals(2, QuicVarInt.lengthFromFirstByte(0x40))
        assertEquals(4, QuicVarInt.lengthFromFirstByte(0x80))
        assertEquals(8, QuicVarInt.lengthFromFirstByte(0xc0))
        assertEquals(8, QuicVarInt.lengthFromFirstByte(0xc0.toByte().toInt())) // sign-extended byte
        assertEquals(2, QuicVarInt.lengthFromFirstByte(0x140))
    }

    @Test
    fun aValueOutOfRangeIsRefusedAndWritesNothing() {
        for (bad in listOf(-1L, Long.MIN_VALUE, QuicVarInt.MAX_VALUE + 1, Long.MAX_VALUE)) {
            assertTrue(!QuicVarInt.isEncodable(bad))
            assertFailsWith<QuicVarIntOutOfRange>("size $bad") { QuicVarInt.encodedSize(bad) }
            val buf = BufferFactory.Default.allocate(8.bytes)
            assertFailsWith<QuicVarIntOutOfRange>("write $bad") { QuicVarInt.write(buf, bad) }
            assertEquals(0, buf.position(), "nothing written for $bad")
        }
    }

    @Test
    fun aVarIntThatIsNotWholeIsNeedsMoreAtEveryCut() {
        for ((value, bytes) in golden) {
            for (cut in 0 until bytes.size) {
                val partial = bufferOf(*bytes.take(cut).toIntArray())
                assertEquals(QuicVarInt.NEEDS_MORE, QuicVarInt.get(partial, 0), "$value cut at $cut")
                if (cut > 0) {
                    assertFailsWith<BufferUnderflowException> { QuicVarInt.read(partial) }
                    assertEquals(0, partial.position(), "a truncated read does not move")
                }
            }
        }
    }

    @Test
    fun getAtAnOffsetAndFromAByteArray() {
        val buf = bufferOf(0xff, 0xff, 0x7b, 0xbd, 0x25)
        assertEquals(15293L, QuicVarInt.get(buf, 2))
        assertEquals(37L, QuicVarInt.get(buf, 4))
        assertEquals(QuicVarInt.NEEDS_MORE, QuicVarInt.get(buf, 5))
        val bytes = byteArrayOf(0x00, 0x7b, 0xbd.toByte(), 0x25)
        assertEquals(15293L, QuicVarInt.get(bytes, 1, 4))
        assertEquals(QuicVarInt.NEEDS_MORE, QuicVarInt.get(bytes, 1, 2))
        assertEquals(37L, QuicVarInt.peek(3, 4) { bytes[it].toInt() })
    }
}
