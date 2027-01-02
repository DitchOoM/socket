package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerAnswering
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicMigration
import com.ditchoom.quic.QuicNetwork
import com.ditchoom.quic.QuicStaysBecause
import com.ditchoom.quic.StandbyLinkChange
import com.ditchoom.quic.quiche.core.path.FeedWake
import com.ditchoom.transport.network.StandbyGrant
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * What `connection.network` answers: [QuicNetwork.Moves] only for a client that holds a standby link and whose handshake settled that moving
 * is possible, and [QuicNetwork.Stays] with the one reason that holds for every other connection. `answering` is on every connection, a
 * server's too.
 */
class QuicNetworkVirtualTests {
    private val plain =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(60.seconds) as IdleTimeout.After.Made.Ok).timeout)

    @Test
    fun aServerConnectionStaysBecauseItIsAServerAndItsPeerIsNotWatched() {
        VirtualPair.with(plain) { pair ->
            val server = pair.accept().public()
            assertEquals(QuicNetwork.Stays(QuicStaysBecause.ServerSide), server.network)
            assertEquals(PeerAnswering.NotWatched, server.answering.value)
            pair.runFor(5.seconds)
            assertEquals(PeerAnswering.NotWatched, server.answering.value, "a server never watches its client")
        }
    }

    @Test
    fun aClientWithNoStandbyLinkOnTheDeviceStays() {
        VirtualPair.with(plain) { pair ->
            assertEquals(
                QuicNetwork.Stays(QuicStaysBecause.NoStandbyLink),
                pair.client.connection
                    .public()
                    .network,
            )
        }
    }

    /** What the handshake settled beats an open door: a peer that forbids moving, an engine that cannot, and this end's own choice are what the app reads. */
    @Test
    fun anOpenDoorMovesOnlyWhereTheHandshakeSettledThatMovingIsPossible() {
        val door = StandbyDoor.Open(StandbyAsks(FeedWake(), StandbyLink.OnDemand), UntakenStandby(StandbyGrant.Granted))
        val asked = { _: StandbyLink -> StandbyLinkChange.Asked }
        assertIs<QuicNetwork.Moves>(door.networkOf(QuicMigration.Possible, asked))
        assertEquals(QuicNetwork.Stays(QuicMigration.PeerForbids), door.networkOf(QuicMigration.PeerForbids, asked))
        assertEquals(QuicNetwork.Stays(QuicMigration.EngineCannot), door.networkOf(QuicMigration.EngineCannot, asked))
        assertEquals(QuicNetwork.Stays(QuicMigration.SwitchedOff), door.networkOf(QuicMigration.SwitchedOff, asked))
    }

    /** A door that is shut says why, whatever the handshake settled. */
    @Test
    fun aShutDoorStaysForItsOwnReason() {
        val asked = { _: StandbyLink -> StandbyLinkChange.Asked }
        for (why in listOf(QuicStaysBecause.CallersSocket, QuicStaysBecause.NoNetworkMonitor, QuicStaysBecause.NoStandbyLink)) {
            assertEquals(QuicNetwork.Stays(why), StandbyDoor.Shut(why).networkOf(QuicMigration.Possible, asked))
        }
    }

    @Test
    fun aClientThatHoldsAStandbyLinkMovesAndOnlyThenCanChangeIt() =
        standbyRun { run ->
            val network =
                assertIs<QuicNetwork.Moves>(
                    run.pair.client.connection
                        .public()
                        .network,
                )
            assertIs<StandbyLinkChange.Asked>(network.changeStandbyLink(StandbyLink.OnDemand))
            assertEquals(
                QuicNetwork.Stays(QuicStaysBecause.ServerSide),
                run.served
                    .await()
                    .public()
                    .network,
            )
        }
}
