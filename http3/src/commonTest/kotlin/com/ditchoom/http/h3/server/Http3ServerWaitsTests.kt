package com.ditchoom.http.h3.server

import com.ditchoom.http.server.ServerWaits
import com.ditchoom.io.Deadline
import com.ditchoom.transport.TransportConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

/** What of [ServerWaits.write] becomes of an HTTP/3 connection's configuration. */
class Http3ServerWaitsTests {
    @Test
    fun theServersWritesEndAfterItsWriteWaitUnlessTheAppSetAPolicyOfItsOwn() {
        val plain = TransportConfig.Default
        assertEquals(Deadline.Within(60.seconds), Http3Told().served(plain).writePolicy)
        assertEquals(
            Deadline.Within(5.seconds),
            Http3Told(waits = ServerWaits.Default.withWrite(Deadline.Within(5.seconds)))
                .served(plain)
                .writePolicy,
        )
        val own = plain.withWritePolicy(Deadline.Within(2.seconds))
        assertEquals(Deadline.Within(2.seconds), Http3Told().served(own).writePolicy, "the app's own policy wins")
        assertEquals(
            Deadline.UntilClosed,
            Http3Told(waits = ServerWaits.Default.withWrite(Deadline.UntilClosed))
                .served(plain)
                .writePolicy,
            "an infinite wait leaves writes without a limit",
        )
        assertSame(plain, Http3Told(waits = ServerWaits.Default.withWrite(Deadline.UntilClosed)).served(plain))
    }
}
