package com.ditchoom.http.h3.server

import com.ditchoom.http.WaitOutOfRange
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
        assertEquals(Deadline.Within(30.seconds), options.headWait)
        assertEquals(Deadline.Within(60.seconds), options.contentWait)
        assertEquals(Deadline.Within(60.seconds), options.writeWait)
    }

    @Test
    fun aWaitIsSetPerFieldAndAnotherIsLeftAlone() {
        val options =
            Http3ServerOptions.Default
                .withHeadWait(Deadline.Within(5.seconds))
                .withContentWait(Deadline.Within(7.seconds))
                .withWriteWait(Deadline.Within(9.seconds))
        assertEquals(
            Triple(Deadline.Within(5.seconds), Deadline.Within(7.seconds), Deadline.Within(9.seconds)),
            Triple(options.headWait, options.contentWait, options.writeWait),
        )
        val onlyContent = Http3ServerOptions.Default.withContentWait(Deadline.Within(7.seconds))
        assertEquals(Deadline.Within(30.seconds), onlyContent.headWait)
    }

    @Test
    fun aWaitNotAboveZeroIsRefused() {
        for (bad in listOf(Duration.ZERO, (-1).seconds)) {
            assertFailsWith<WaitOutOfRange> { Http3ServerOptions.Default.withHeadWait(Deadline.Within(bad)) }
            assertFailsWith<WaitOutOfRange> { Http3ServerOptions.Default.withContentWait(Deadline.Within(bad)) }
            assertFailsWith<WaitOutOfRange> { Http3ServerOptions.Default.withWriteWait(Deadline.Within(bad)) }
        }
    }

    @Test
    fun theServersWritesEndAfterItsWriteWaitUnlessTheAppSetAPolicyOfItsOwn() {
        val plain = TransportConfig.Default
        assertEquals(Deadline.Within(60.seconds), Http3ServerOptions.Default.served(plain).writePolicy)
        assertEquals(
            Deadline.Within(5.seconds),
            Http3ServerOptions.Default
                .withWriteWait(Deadline.Within(5.seconds))
                .served(plain)
                .writePolicy,
        )
        val own = plain.withWritePolicy(Deadline.Within(2.seconds))
        assertEquals(Deadline.Within(2.seconds), Http3ServerOptions.Default.served(own).writePolicy, "the app's own policy wins")
        assertEquals(
            Deadline.UntilClosed,
            Http3ServerOptions.Default
                .withWriteWait(Deadline.UntilClosed)
                .served(plain)
                .writePolicy,
            "an infinite wait leaves writes without a limit",
        )
        assertSame(plain, Http3ServerOptions.Default.withWriteWait(Deadline.UntilClosed).served(plain))
    }
}
