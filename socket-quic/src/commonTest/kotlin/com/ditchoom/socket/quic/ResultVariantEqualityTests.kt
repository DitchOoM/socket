package com.ditchoom.socket.quic

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** A public result variant compares by what it carries, so a caller's `assertEquals` and `when` can rely on it. */
class ResultVariantEqualityTests {
    @Test
    fun aVariantWithAPayloadEqualsAnotherCarryingTheSame() {
        assertEquals(
            ScopedRead.End.ConnectionEnded(QuicConnectionEnd.IdleTimeout),
            ScopedRead.End.ConnectionEnded(QuicConnectionEnd.IdleTimeout),
        )
        assertNotEquals<ScopedRead.End>(
            ScopedRead.End.ConnectionEnded(QuicConnectionEnd.IdleTimeout),
            ScopedRead.End.ConnectionEnded(QuicConnectionEnd.Released),
        )
    }

    @Test
    fun aVariantFormerlyWithoutAPayloadIsAnObject() {
        assertEquals(QuicCloseOutcome.LimitReached, QuicCloseOutcome.LimitReached)
        assertEquals(
            QuicCloseOutcome.EndedFirst(QuicConnectionEnd.Released),
            QuicCloseOutcome.EndedFirst(QuicConnectionEnd.Released),
        )
    }
}
