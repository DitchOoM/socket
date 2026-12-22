package com.ditchoom.http.h3.server

import com.ditchoom.io.Deadline
import com.ditchoom.transport.TransportConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The waits an HTTP/3 server states itself, now that a plain connection has no read or write limit: named as `H1ServerSettings`' are. */
class Http3ServerWaitsTests {
    @Test
    fun theDefaultsAreTheHttp1ServersHeadWaitAndAMinuteForContentAndWrites() {
        val options = Http3ServerOptions.Default
        assertEquals(30.seconds, options.headWait)
        assertEquals(60.seconds, options.contentWait)
        assertEquals(60.seconds, options.writeWait)
    }

    @Test
    fun aWaitIsSetPerFieldAndAnotherIsLeftAlone() {
        val options =
            Http3ServerOptions.Default
                .withHeadWait(5.seconds)
                .withContentWait(7.seconds)
                .withWriteWait(9.seconds)
        assertEquals(Triple(5.seconds, 7.seconds, 9.seconds), Triple(options.headWait, options.contentWait, options.writeWait))
        assertEquals(30.seconds, Http3ServerOptions.Default.withContentWait(7.seconds).headWait)
    }

    @Test
    fun aWaitNotAboveZeroIsRefused() {
        for (bad in listOf(Duration.ZERO, (-1).seconds)) {
            assertFailsWith<IllegalArgumentException> { Http3ServerOptions.Default.withHeadWait(bad) }
            assertFailsWith<IllegalArgumentException> { Http3ServerOptions.Default.withContentWait(bad) }
            assertFailsWith<IllegalArgumentException> { Http3ServerOptions.Default.withWriteWait(bad) }
        }
    }

    @Test
    fun theServersWritesEndAfterItsWriteWaitUnlessTheAppSetAPolicyOfItsOwn() {
        val plain = TransportConfig.Default
        assertEquals(Deadline.Within(60.seconds), Http3ServerOptions.Default.served(plain).writePolicy)
        assertEquals(
            Deadline.Within(5.seconds),
            Http3ServerOptions.Default
                .withWriteWait(5.seconds)
                .served(plain)
                .writePolicy,
        )
        val own = plain.withWritePolicy(Deadline.Within(2.seconds))
        assertEquals(Deadline.Within(2.seconds), Http3ServerOptions.Default.served(own).writePolicy, "the app's own policy wins")
        assertEquals(
            Deadline.UntilClosed,
            Http3ServerOptions.Default
                .withWriteWait(Duration.INFINITE)
                .served(plain)
                .writePolicy,
            "an infinite wait leaves writes without a limit",
        )
        assertSame(plain, Http3ServerOptions.Default.withWriteWait(Duration.INFINITE).served(plain))
    }
}
