@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class, InternalQuicApi::class)

package com.ditchoom.http.h3

import com.ditchoom.http.HttpWatch
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.ObservableQuicLink
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicName
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.SlowStep
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** An HTTP/3 connection says which QUIC connection it runs on, once, so the facts of both layers read as one connection's. */
class Http3JoinedTests {
    /** A QUIC connection that was built watched and carries the name its own facts do. */
    @OptIn(InternalSocketApi::class)
    private class Named(
        private val inner: QuicConnection,
        override val name: QuicName,
    ) : QuicConnection by inner,
        ObservableQuicLink {
        override val remotePort: Int = 0

        override fun observe(
            watch: Watch.On,
            at: Where.Link,
            slowStep: SlowStep,
        ) = Unit

        override fun threw(
            cause: Throwable,
            received: Long,
            sent: Long,
        ) = Unit
    }

    @Test
    fun anHttp3ConnectionOnANamedQuicConnectionJoinsItOnce() =
        recordedTest {
            val told = ToldFacts()
            val below = Where.Link("quic#7")
            val link = QuicLink(Named(FakeQuicConnection(), QuicName.Named(below)), told.config)
            val joined = told.next<Joined>()
            assertEquals(below, joined.on)
            assertTrue(joined.at.toString().startsWith("h3#"), "its own name: ${joined.at}")
            assertEquals(joined.at, (link.watch as HttpWatch.On).at)
            assertTrue("quic#7" in joined.toString(), joined.toString())
            assertEquals(1, told.all().count { it is Joined })
            println("JOINED: $joined")
        }

    @Test
    fun aQuicConnectionBuiltUnwatchedIsNotJoined() =
        recordedTest {
            val told = ToldFacts()
            QuicLink(Named(FakeQuicConnection(), QuicName.Unnamed), told.config)
            QuicLink(FakeQuicConnection(), told.config)
            assertEquals(0, told.all().count { it is Joined })
        }
}
