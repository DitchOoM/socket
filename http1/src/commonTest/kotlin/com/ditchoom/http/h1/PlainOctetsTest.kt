package com.ditchoom.http.h1

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Syntax
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.fail

/**
 * The scanner's eight-octet check of a field value agrees with the octet rule: true only when every octet is a field
 * value octet other than HTAB, for every octet value at every place and for random words.
 */
@OptIn(ExperimentalHttpApi::class)
class PlainOctetsTest {
    private fun byRule(word: Long): Boolean =
        (0 until 8).all { i ->
            val c = ((word ushr (8 * i)) and 0xFF).toInt()
            c != HTAB && Syntax.isFieldValueOctet(c)
        }

    @Test
    fun everyOctetAtEveryPlaceAgreesWithTheRule() {
        val filler = 0x6161616161616161L // "aaaaaaaa"
        for (place in 0 until 8) {
            for (c in 0..0xFF) {
                val word = (filler and (0xFFL shl (8 * place)).inv()) or (c.toLong() shl (8 * place))
                assertEquals(byRule(word), plainOctets(word), "octet 0x${c.toString(16)} at $place")
            }
        }
    }

    @Test
    fun randomWordsAgreeWithTheRule() {
        val random = Random(20261207)
        repeat(200_000) {
            // Mostly printable octets, some controls, DEL and obs-text, so both answers are common.
            var word = 0L
            for (i in 0 until 8) {
                val c =
                    when (random.nextInt(10)) {
                        0 -> random.nextInt(0x20)
                        1 -> 0x7F
                        2 -> 0x80 + random.nextInt(0x80)
                        else -> 0x20 + random.nextInt(0x5F)
                    }
                word = word or (c.toLong() shl (8 * i))
            }
            // The message is made only for a failure: 200,000 of them run past JavaScript's test limit.
            val agrees = byRule(word)
            if (agrees != plainOctets(word)) fail("word 0x${word.toULong().toString(16)}: the rule says $agrees")
        }
    }

    @Test
    fun aBorrowAcrossOctetsCannotHideAControl() {
        // A control after (above) an octet that borrows: both orders.
        assertFalse(plainOctets(0x6100616161616161L))
        assertFalse(plainOctets(0x0061616161616100L))
        assertFalse(plainOctets(0x7F7F7F7F7F7F7F7FL))
    }

    private companion object {
        const val HTAB = 0x09
    }
}
