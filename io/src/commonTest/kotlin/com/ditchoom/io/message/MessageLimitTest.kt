package com.ditchoom.io.message

import com.ditchoom.buffer.bytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * The shape webrtc's `ReceiveMessageLimit` had, in io: `Unbounded` is the wire's `0` and admits everything, `Bytes` cannot hold
 * zero, so the inverted reading ("0 accepts nothing") has no value to be read from.
 */
class MessageLimitTest {
    @Test
    fun unboundedAdmitsEverything() {
        assertEquals(true, MessageLimit.Unbounded.admits(0L))
        assertEquals(true, MessageLimit.Unbounded.admits(Long.MAX_VALUE))
    }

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
