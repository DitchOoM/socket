package com.ditchoom.quic

import com.ditchoom.io.Deadline
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** A QUIC stream waits for its peer without a limit unless the app sets one; the connection's idle timeout is what finds a peer that is gone. */
class NoDefaultStreamDeadlineTests {
    @Test
    fun aStreamReadHasNoLimitByDefault() {
        assertEquals(Deadline.UntilClosed, QuicOptions.Default.streamReadPolicy)
    }

    @Test
    fun anAppsOwnStreamReadLimitIsKept() {
        assertEquals(Deadline.Within(3.seconds), QuicOptions.Default.withStreamReadPolicy(Deadline.Within(3.seconds)).streamReadPolicy)
    }
}
