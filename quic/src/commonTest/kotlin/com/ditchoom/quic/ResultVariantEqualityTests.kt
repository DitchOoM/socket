package com.ditchoom.quic

import com.ditchoom.io.LocalStall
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
            ScopedRead.End.ConnectionEnded(QuicConnectionEnd.Closed.ByUs.Released),
        )
    }
}
