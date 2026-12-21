package com.ditchoom.io.message

import com.ditchoom.buffer.bytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * A limit is a positive number of bytes and nothing else: there is no value for "no ceiling" and none for zero, so neither the
 * inverted reading ("0 accepts nothing") nor the wire's "0 means everything" has a value to be read from.
 */
class MessageLimitTest {
    @Test
    fun aBytesLimitAdmitsUpToAndIncludingItsSize() {
        val limit = assertIs<MessageLimit.Made.Limit>(MessageLimit.of(10.bytes)).limit
        assertEquals(true, limit.admits(0L))
        assertEquals(true, limit.admits(10L))
        assertEquals(false, limit.admits(11L))
    }

    @Test
    fun aLimitOfZeroOrLessIsRefusedNotMadeIntoAnInvertedOne() {
        assertSame(MessageLimit.Made.NotPositive, MessageLimit.of(0.bytes))
        assertSame(MessageLimit.Made.NotPositive, MessageLimit.of((-1).bytes))
    }

    @Test
    fun theLargestLimitStillAdmitsOnlyUpToItself() {
        val limit = assertIs<MessageLimit.Made.Limit>(MessageLimit.of(Long.MAX_VALUE.bytes)).limit
        assertEquals(true, limit.admits(Long.MAX_VALUE))
    }

    @Test
    fun theDefaultIs256KiB() {
        assertEquals(262_144L, MessageLimit.Default.size.inWholeBytes)
    }

    @Test
    fun twoLimitsOfTheSameSizeAreEqual() {
        val a = assertIs<MessageLimit.Made.Limit>(MessageLimit.of(5.bytes)).limit
        val b = assertIs<MessageLimit.Made.Limit>(MessageLimit.of(5.bytes)).limit
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }
}
