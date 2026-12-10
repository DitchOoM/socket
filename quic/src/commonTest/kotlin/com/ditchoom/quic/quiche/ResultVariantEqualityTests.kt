package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicCloseOutcome
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.ScopedRead
import com.ditchoom.transport.LocalStall
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** A public result variant compares by what it carries, so a caller's `assertEquals` and `when` can rely on it. */
class ResultVariantEqualityTests {
    @Test
    fun aVariantWithAPayloadEqualsAnotherCarryingTheSame() {
        assertEquals(
            ScopedRead.End.ConnectionEnded(QuicConnectionEnd.TimedOut.Idle(LocalStall.Unsupported)),
            ScopedRead.End.ConnectionEnded(QuicConnectionEnd.TimedOut.Idle(LocalStall.Unsupported)),
        )
        assertNotEquals<ScopedRead.End>(
            ScopedRead.End.ConnectionEnded(QuicConnectionEnd.TimedOut.Idle(LocalStall.Unsupported)),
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
