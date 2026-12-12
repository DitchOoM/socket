package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.utf8Size
import kotlin.test.Test
import kotlin.test.assertEquals

/** A C string argument holds the text's UTF-8 bytes and one NUL, whatever the text: a path may be anything. */
class NullTerminatedTests {
    @Test
    fun anAsciiPathIsItsBytesAndANul() = holdsEveryByte("/tmp/anchors")

    @Test
    fun aPathWithTwoByteCharactersIsItsUtf8BytesAndANul() = holdsEveryByte("/tmp/café/éèê.pem")

    @Test
    fun aPathWithThreeAndFourByteCharactersIsItsUtf8BytesAndANul() = holdsEveryByte("/tmp/日本語/🔒.pem")

    private fun holdsEveryByte(text: String) {
        val size = text.utf8Size()
        val c = nullTerminated(text, BufferFactory.Default)
        assertEquals(size + 1, c.remaining(), "the UTF-8 bytes and the NUL")
        assertEquals(0.toByte(), c[size], "the NUL ends the string")
        val expected = text.encodeToByteArray()
        for (i in 0 until size) assertEquals(expected[i], c[i], "byte $i")
    }
}
