package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.MigrationPolicy
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.LinkSocketRefused
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.testing.peerKeyOf
import com.ditchoom.quic.quiche.core.testing.unnamedRefusal
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.quic.quiche.link.LinkRefused
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The socket that carries a client fails for good, as a phone's does when its mobile line changes or the system takes it from a
 * suspended app. A client that moves on its own lives on without a path: another socket is asked at once, again on a ladder and at
 * each network news, and however each of them is refused the connection ends only when its idle timeout passes, by that name.
 */
class CoreSocketLostVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(IDLE) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    /** What the system says of a socket whose network is gone, on each platform. */
    private val deaths: Map<String, () -> DatagramRefusal> =
        mapOf(
            "closed, or taken by the system" to { DatagramRefusal.LinkRefusal.Closed },
            "an error with no name" to { named(DatagramRefusal.LinkRefusal.Broken.Unnamed) },
            "a number with no leaf" to {
                named(
                    DatagramRefusal.LinkRefusal.Broken.Os
                        .of(57),
                )
            },
            "not permitted" to { DatagramRefusal.PeerRefusal.NotPermitted },
            "network unreachable, for good" to { DatagramRefusal.PeerRefusal.Unreachable.Network },
        )

    /** How a new socket is refused while there is no network. */
    private val refusals: List<DatagramRefusal> =
        listOf(
            DatagramRefusal.LinkRefusal.NetworkGone,
            DatagramRefusal.PeerRefusal.Unreachable.Host,
            DatagramRefusal.PeerRefusal.Unreachable.Network,
            DatagramRefusal.PeerRefusal.NotPermitted,
            DatagramRefusal.Address.Unavailable,
            DatagramRefusal.Address.FamilyUnsupported,
            DatagramRefusal.Address.NotPermitted,
            DatagramRefusal.Pin.NetworkGone,
            DatagramRefusal.Descriptors.Process,
            DatagramRefusal.LinkRefusal.Broken.Invalid,
            DatagramRefusal.LinkRefusal.Broken.OutOfMemory,
            DatagramRefusal.LinkRefusal.Broken.Aborted,
        )

    @Test
    fun offlineForOneSecondThenOnAnotherNetworkTheSameConnectionLives() = livesThrough(1.seconds)

    @Test
    fun offlineForFourSecondsThenOnAnotherNetworkTheSameConnectionLives() = livesThrough(4.seconds)

    @Test
    fun offlineForTwentySecondsThenOnAnotherNetworkTheSameConnectionLives() = livesThrough(20.seconds)

    private fun livesThrough(offline: Duration) {
        for ((name, death) in deaths) {
            networkRun { run ->
                val pair = run.pair
                run.monitor.state.value = NetworkState.Offline
                pair.defaultDark = true
                pair.refuseOpens = true
                refusals.forEach { pair.openAnswers += Beside.Refused(Thrown(LinkSocketRefused(it))) }
                pair.openAnswers += Beside.Unpinnable
                pair.carryingDies(death())
                pair.runFor(offline)
                assertIs<EdgeEnd.Open>(pair.client.connection.end(), "$name: offline for $offline ended it")
                pair.openAnswers.clear()
                pair.refuseOpens = false
                pair.defaultDark = false
                pair.unpinnedHost = peerKeyOf(OTHER_ADDRESS, 0)
                run.route = RouteSource.Resolved(OTHER_ADDRESS)
                val back = pair.now()
                run.monitor.names(CELLULAR)
                pair.runUntil(within = 5.seconds) { pair.promotedAt >= back }
                pair.runFor(500.milliseconds)
                assertIs<EdgeEnd.Open>(pair.client.connection.end(), "$name: the new network did not save it")
                assertTrue(
                    pair.promotedAt - back <= SOON,
                    "$name: a path only ${(pair.promotedAt - back) / 1_000_000} ms after the network was back",
                )
                assertEquals(peerKeyOf(OTHER_ADDRESS, 0).lo, run.carried.local.lo, "$name: it does not carry on the new network's address")
            }
        }
    }

    /** The same from and onto an IPv6 address: the replacement is asked in the family of the socket that was lost. */
    @Test
    fun aSocketOnAnIpv6AddressIsReplacedOnOneAsAnIpv4OneIs() =
        VirtualPair.with(options) { pair ->
            pair.unpinnedHost = peerKeyOf(IPV6_ADDRESS, 0)
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runUntil(within = 2.seconds) { pair.promotedAt > 0 }
            assertEquals(PeerFamily.V4, pair.bindsAsked.last().family)
            pair.runFor(1.seconds)
            assertEquals(PeerFamily.V6, pair.clientAddress().family, "precondition: an IPv6 address carries")
            val from = pair.now()
            pair.refuseOpens = true
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runFor(4.seconds)
            assertEquals(PeerFamily.V6, pair.bindsAsked.last().family)
            assertIs<EdgeEnd.Open>(pair.client.connection.end())
            pair.refuseOpens = false
            pair.runUntil(within = 5.seconds) { pair.promotedAt > from }
            assertIs<EdgeEnd.Open>(pair.client.connection.end())
        }

    /** The system took the socket and the network is fine: no news comes, and none is waited for. */
    @Test
    fun aSocketTakenOnAWorkingNetworkIsReplacedAtOnceWithoutAnyNews() =
        VirtualPair.with(options) { pair ->
            val from = pair.now()
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runUntil(within = 2.seconds) { pair.promotedAt >= from }
            assertTrue(pair.promotedAt - from <= SOON, "replaced only after ${(pair.promotedAt - from) / 1_000_000} ms")
            assertIs<EdgeEnd.Open>(pair.client.connection.end())
            assertEquals(1, pair.clientSockets, "the dead socket was kept")
            val marks = ArrayList<String>()
            launch { pair.client.connection.dumpFlight(TraceSink { if (it is TraceEvent.PathState) marks += it.phase }) }
            pair.runUntil { marks.isNotEmpty() }
            assertTrue("SocketLost" in marks, "the observer is not told that there is no path: $marks")
            assertTrue(marks.indexOf("SocketLost") < marks.lastIndexOf("Migrated"), "$marks")
        }

    /** With no news at all each refused attempt is followed by another, ever further apart. */
    @Test
    fun aRefusedReplacementIsAskedAgainAtGrowingIntervalsWithoutAnyNews() =
        VirtualPair.with(options) { pair ->
            pair.refuseOpens = true
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runFor(100.milliseconds)
            assertEquals(1, pair.opensAsked, "asked at once, once")
            pair.runFor(10.seconds)
            val asked = pair.opensAsked
            assertTrue(asked in 5..7, "250 ms doubling: $asked asks in 10 s")
            pair.refuseOpens = false
            pair.runUntil(within = 10.seconds) { pair.promotedAt > 0 }
            assertIs<EdgeEnd.Open>(pair.client.connection.end())
        }

    /** The replacement fails too, before it carried: the next one is asked, and the connection lives. */
    @Test
    fun aReplacementThatDiesBeforeItCarriesIsReplacedToo() =
        VirtualPair.with(options) { pair ->
            pair.defaultDark = true
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runUntil(within = 1.seconds) { pair.clientSockets == 2 }
            pair.secondDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runFor(1.milliseconds)
            pair.defaultDark = false
            pair.runUntil(within = 5.seconds) { pair.promotedAt > 0 }
            assertIs<EdgeEnd.Open>(pair.client.connection.end())
        }

    @Test
    fun offlinePastTheIdleLimitEndsAsTheIdleReasonAndNeverAsARefusal() =
        networkRun { run ->
            val pair = run.pair
            run.monitor.state.value = NetworkState.Offline
            pair.defaultDark = true
            pair.refuseOpens = true
            val from = pair.now()
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runUntil(within = IDLE * 2) { pair.client.connection.end() is EdgeEnd.Ended }
            assertEquals<ConnEnd>(ConnEnd.NetworkLost, assertIs<EdgeEnd.Ended>(pair.client.connection.end()).end)
            assertTrue(pair.now() - from >= (IDLE - 1.seconds).inWholeNanoseconds, "ended before the idle limit")
        }

    @Test
    fun withNoNewsOfTheNetworkTheEndIsThePlainIdleTimeout() =
        VirtualPair.with(options) { pair ->
            pair.refuseOpens = true
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runUntil(within = IDLE * 2) { pair.client.connection.end() is EdgeEnd.Ended }
            assertIs<ConnEnd.IdleTimeout>(assertIs<EdgeEnd.Ended>(pair.client.connection.end()).end)
        }

    /** A connection told never to move has no other socket to wait for: it ends as its socket did. */
    @Test
    fun aConnectionThatDoesNotMoveOnItsOwnEndsWithItsSocket() =
        VirtualPair.with(options.withMigration(MigrationPolicy.Manual)) { pair ->
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runUntil(within = 1.seconds) { pair.client.connection.end() is EdgeEnd.Ended }
            assertIs<ConnEnd.SocketFailed>(assertIs<EdgeEnd.Ended>(pair.client.connection.end()).end)
            assertEquals(0, pair.opensAsked)
        }

    private fun named(refusal: DatagramRefusal): DatagramRefusal = unnamedRefusal(LinkRefused(refusal))

    /** A pair whose client's real network feed and an echo run on its virtual time, with no standby link attached. */
    private fun networkRun(body: suspend (StandbyRun) -> Unit) = standbyRun(options, attached = false) { body(it) }

    private companion object {
        val IDLE = 30.seconds
        val CELLULAR = NetworkId.Link(NetworkKind.Cellular, 7L)
        const val OTHER_ADDRESS = "127.0.0.9"
        const val IPV6_ADDRESS = "2001:db8::9"

        /** A few round trips of the pair's 60 ms, and no rung of the ladder's waits. */
        const val SOON = 240_000_000L
    }
}
