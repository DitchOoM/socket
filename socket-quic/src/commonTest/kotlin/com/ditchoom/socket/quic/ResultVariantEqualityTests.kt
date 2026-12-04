package com.ditchoom.socket.quic

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** A public result variant compares by what it carries, so a caller's `assertEquals` and `when` can rely on it. */
class ResultVariantEqualityTests {
    @Test
    fun aVariantWithAPayloadEqualsAnotherCarryingTheSame() {
        assertEquals(
            ScopedRead.End.ConnectionEnded(QuicConnectionEnd.TimedOut.Idle),
            ScopedRead.End.ConnectionEnded(QuicConnectionEnd.TimedOut.Idle),
        )
        assertNotEquals<ScopedRead.End>(
            ScopedRead.End.ConnectionEnded(QuicConnectionEnd.TimedOut.Idle),
            ScopedRead.End.ConnectionEnded(QuicConnectionEnd.Lifecycle.Released),
        )
    }

    @Test
    fun aVariantFormerlyWithoutAPayloadIsAnObject() {
        assertEquals(QuicCloseOutcome.LimitReached, QuicCloseOutcome.LimitReached)
        assertEquals(
            QuicCloseOutcome.EndedFirst(QuicConnectionEnd.Lifecycle.Released),
            QuicCloseOutcome.EndedFirst(QuicConnectionEnd.Lifecycle.Released),
        )
    }
}
