@file:OptIn(InternalHttpApi::class)

package com.ditchoom.http

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** What stands for a secret is as long as it, in both forms HPACK has. */
class HuffmanStandInTest {
    private val memory = BufferFactory.managed()

    private fun octets(text: String): PlatformBuffer {
        val b = memory.allocate((text.length + 1).bytes)
        for (c in text) b.writeByte(c.code.toByte())
        return b
    }

    private fun values() =
        sequence {
            val alphabets =
                listOf(
                    "0123456789abcdef",
                    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=",
                    "XZ&*,;",
                    "\\<`{|}~^#>!?\"()",
                    (0x80..0xFF).map { it.toChar() }.joinToString(""),
                    (0x21..0x7E).map { it.toChar() }.joinToString("") + (0x80..0xFF).map { it.toChar() }.joinToString(""),
                )
            val random = Random(7)
            for (alphabet in alphabets) {
                for (n in 1..40) repeat(20) { yield((1..n).map { alphabet[random.nextInt(alphabet.length)] }.joinToString("")) }
            }
            for (a in 0x21..0xFF) if (a != 0x7F) yield(a.toChar().toString())
        }

    @Test
    fun aSentValueTakesTheSameFormAndLength() {
        for (value in values()) {
            for (number in 0..2) {
                val shown = HuffmanStandIn.of(octets(value), 0, value.length, number)
                assertEquals(value.length, shown.length)
                val real = Huffman.encodedLength(value)
                val stand = Huffman.encodedLength(shown)
                assertEquals(minOf(real, value.length), minOf(stand, shown.length), "$value and $shown")
            }
        }
    }

    @Test
    fun differentValuesOfOneLengthStayDifferent() {
        val value = octets("0123456789abcdef")
        assertEquals(1_000, (0 until 1_000).map { HuffmanStandIn.of(value, 0, 16, it) }.toSet().size)
    }

    @Test
    fun aReceivedCodeKeepsItsLengthAndWhetherItIsAValue() {
        val broken =
            listOf("a\u0001bcdef", " abcdef", "abcdef ", "\tabc", "abc\u007F", "\u0000", "\n", "ab\r\nset-cookie: q", "\u0016xyzzy")
        for (value in values() + broken) {
            val coded = Huffman.encodedLength(value)
            val from = octets(value)
            for (shown in listOf(
                HuffmanStandIn.received(from, 0, value.length, coded),
                HuffmanStandIn.receivedPlain(from, 0, value.length),
            )) {
                assertEquals(value.length, shown.length, "$value and $shown")
                assertEquals(
                    FieldRules.checkValue(from, 0, value.length) === FieldVerdict.Accepted,
                    FieldRules.checkValue(octets(shown), 0, shown.length) === FieldVerdict.Accepted,
                    "$value and $shown",
                )
            }
            assertEquals(coded, Huffman.encodedLength(HuffmanStandIn.received(from, 0, value.length, coded)), value)
            if (value.length > 8 && value !in broken) assertNotEquals(value, HuffmanStandIn.received(from, 0, value.length, coded))
        }
    }
}
