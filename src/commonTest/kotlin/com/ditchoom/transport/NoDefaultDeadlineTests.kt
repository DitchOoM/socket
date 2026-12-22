package com.ditchoom.transport

import com.ditchoom.io.Deadline
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** A plain connection waits for its peer without a limit unless the app sets one; connecting keeps its own budget. */
class NoDefaultDeadlineTests {
    @Test
    fun readsAndWritesHaveNoLimitByDefault() {
        assertEquals(Deadline.UntilClosed, TransportConfig.Default.readPolicy)
        assertEquals(Deadline.UntilClosed, TransportConfig.Default.writePolicy)
    }

    @Test
    fun connectingStillHasItsBudget() {
        assertEquals(15.seconds, TransportConfig.Default.connectTimeout)
    }

    @Test
    fun anAppsOwnLimitIsKept() {
        val config = TransportConfig.Default.withReadPolicy(Deadline.Within(3.seconds)).withWritePolicy(Deadline.Within(4.seconds))
        assertEquals(Deadline.Within(3.seconds), config.readPolicy)
        assertEquals(Deadline.Within(4.seconds), config.writePolicy)
    }
}
