package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.quiche.core.conn.Carried
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.sim.SimNetworkMonitor
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.network.AllowedRoutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A connection on a radio beside the default network hears of its own radio and of nothing else. Real quiche, core and feed on virtual time. */
class PinnedRadioFeedTests {
    private fun network(handle: Long) = SocketPin.Network(NetworkId.Link(NetworkKind.Wifi, handle), NetworkPin.Handle(handle))

    private class Run(
        val pair: VirtualPair,
        val radio: MutableStateFlow<RadioNow>,
    ) {
        val carried: Carried get() =
            pair.client.parts.carried
                .read()

        /** The sockets opened after the first, by the network each was put on. */
        val asked: List<SocketPin> get() = pair.pins
    }

    /** The radio joined [first] as the connection was made; its first socket stands for one there, and dies with the default route. */
    private fun onRadio(
        first: SocketPin.Network,
        onMove: OnMove = OnMove.Migrate,
        body: suspend CoroutineScope.(Run) -> Unit,
    ) = VirtualPair.with(STANDBY_OPTIONS, pin = first) { pair ->
        val radio = MutableStateFlow<RadioNow>(RadioNow.Attached(first))
        val feed = Job(coroutineContext[Job])
        followRadio(
            FirstPin.Radio(NetworkKind.Wifi, first, radio),
            AllowedRoutes(
                AllowedNetworks.All,
                QUIC_AROUND_VPN,
                Dialed.Target(Dial("192.0.2.1", 443)),
                SimNetworkMonitor.on(NetworkId.Link(NetworkKind.Ethernet, 9L)),
            ),
            NetworkSight.Unobserved,
            onMove,
            ClientFeed(pair.client.connection, pair.client.parts),
            coroutineContext + feed,
            stands = { _, _ -> },
            tell = pair.client.connection::network,
        )
        pair.runFor(1.seconds)
        body(Run(pair, radio))
        feed.cancel()
    }

    /** The access point went and the phone joined the next one: the connection goes on there, on a socket pinned to it. */
    @Test
    fun aRadioThatJoinsAnotherNetworkTakesItsConnectionAlong() =
        onRadio(network(1)) { run ->
            val next = network(2)
            run.pair.defaultDark = true
            run.radio.value = RadioNow.Lost
            run.pair.runFor(6.seconds)
            assertEquals(emptyList(), run.asked, "asked for a socket while the radio had no network")
            run.radio.value = RadioNow.Attached(next)
            run.pair.runUntil(within = 5.seconds) { run.carried.network == next.id }
            assertTrue(run.asked.all { it === next }, "a socket went elsewhere: ${run.asked}")
            assertIs<EdgeEnd.Open>(
                run.pair.client.connection
                    .end(),
            )
        }

    /** The radio came back to its network, which forgot the path: a fresh port there, and none on the default route. */
    @Test
    fun aSilentPathOnTheSameNetworkGetsAFreshPortThere() {
        val first = network(1)
        onRadio(first) { run ->
            run.pair.defaultDark = true
            run.radio.value = RadioNow.Lost
            run.pair.runFor(1.seconds)
            run.radio.value = RadioNow.Attached(first)
            run.pair.runUntil(within = 10.seconds) { run.carried.network == first.id }
            assertTrue(run.asked.isNotEmpty())
            assertTrue(run.asked.all { it === first }, "a socket went elsewhere: ${run.asked}")
        }
    }

    /** A socket that failed for good is replaced on the radio at once, and on its next network once it has one: never on the default route. */
    @Test
    fun aLostSocketIsReplacedOnTheRadioAlone() =
        onRadio(network(1)) { run ->
            val next = network(2)
            run.pair.refuseOpens = true
            run.radio.value = RadioNow.Lost
            run.pair.carryingDies(DatagramRefusal.LinkRefusal.NetworkGone)
            run.pair.runFor(3.seconds)
            assertTrue(run.asked.isNotEmpty(), "nothing was asked for")
            assertTrue(run.asked.all { it is SocketPin.Network }, "a socket was asked on the default route")
            run.pair.refuseOpens = false
            run.radio.value = RadioNow.Attached(next)
            run.pair.runUntil(within = 20.seconds) { run.carried.network == next.id }
            assertTrue(run.asked.all { it is SocketPin.Network }, "a socket was asked on the default route")
            assertIs<EdgeEnd.Open>(
                run.pair.client.connection
                    .end(),
            )
        }

    /** `MigrationPolicy.Forbidden`: the connection waits on the socket it has. */
    @Test
    fun aConnectionThatMayNotMoveAsksForNothing() =
        onRadio(network(1), OnMove.Stay) { run ->
            run.pair.defaultDark = true
            run.radio.value = RadioNow.Lost
            run.pair.runFor(1.seconds)
            run.radio.value = RadioNow.Attached(network(2))
            run.pair.runFor(10.seconds)
            assertEquals(emptyList(), run.asked)
        }

    /** A connection whose path answers is moved by nothing its radio does. */
    @Test
    fun aPathThatAnswersIsLeftAlone() =
        onRadio(network(1)) { run ->
            run.radio.value = RadioNow.Attached(network(2))
            run.pair.runFor(1.minutes)
            assertEquals(emptyList(), run.asked)
        }
}
