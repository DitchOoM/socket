package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.core.testing.FakePoller
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A client that moves on its own lives on when the system refuses to watch one of its sockets: it asks for another. */
class CorePollerRefusalVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    private val VirtualPair.poller get() = client.loop.poller as FakePoller

    @Test
    fun aReplacementThatIsNotWatchedIsFollowedByAnother() =
        VirtualPair.with(options) { pair ->
            pair.poller.refusedAdds += pair.poller.adds + 1
            val from = pair.now()
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runUntil(within = 5.seconds) { pair.promotedAt > from }
            assertEquals(2, pair.opensAsked)
            livesOnOneSocket(pair)
        }

    @Test
    fun aSocketThatIsNotWatchedOnceItCarriesIsReplaced() =
        VirtualPair.with(options) { pair ->
            pair.poller.refusedAdds += pair.poller.adds + 2
            pair.client.parts.migrate(ANY_V4, RttPrior.CONFIGURED, pair.freshNetwork())
            pair.runUntil(within = 2.seconds) { pair.promotedAt > 0 }
            val from = pair.promotedAt
            pair.runUntil(within = 5.seconds) { pair.promotedAt > from }
            assertEquals(2, pair.opensAsked)
            livesOnOneSocket(pair)
        }

    @Test
    fun aSocketThatCannotBeWatchedForRoomIsReplaced() =
        VirtualPair.with(options) { pair ->
            pair.poller.refusedInterests += 0
            pair.clientSocketFull = true
            pair.client.parts.migrate(ANY_V4, RttPrior.CONFIGURED, pair.freshNetwork())
            pair.runFor(10.milliseconds)
            pair.clientSocketFull = false
            pair.poller.refusedInterests.clear()
            pair.runUntil(within = 5.seconds) { pair.promotedAt > 0 }
            livesOnOneSocket(pair)
        }

    private suspend fun livesOnOneSocket(pair: VirtualPair) {
        pair.runFor(1.seconds)
        assertIs<EdgeEnd.Open>(pair.client.connection.end())
        // A left socket may still drain beside the one that carries.
        assertEquals(pair.clientSockets, pair.poller.watched.size, "${pair.poller.watched}")
    }
}
