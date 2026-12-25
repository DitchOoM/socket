package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.IpAddress
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.LinkAddresses
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkState
import com.ditchoom.network.asLinkAddress
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.core.testing.pathKeyOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A device whose platform says its links, its default route and its network's name apart, as a real monitor does, with a real pair behind
 * it. Whatever the order the platform says them in, the connection ends on the network named last, with one move for each change of the
 * device's network, and answers a request after. Virtual time.
 */
class NetworkFeedDeviceVirtualTests {
    /** A device: the readings its monitor gives, where a datagram to the peer really goes, and what the route probe answers. */
    private class Device(
        links: Map<NetworkId, String>,
    ) : NetworkMonitor {
        override val state = MutableStateFlow<NetworkState>(NetworkState.Routable(WIFI, CONFIRMED))
        override val observationCount = MutableStateFlow(0L)
        override val linkAddresses = MutableStateFlow(reported(links))

        /** The network a datagram to the peer really leaves on, and its address. */
        var real: Pair<NetworkId, String> = WIFI to FIRST

        /** The network that gives out each address, the last to say first. */
        val gives = LinkedHashMap<String, NetworkId>().apply { links.forEach { (network, address) -> put(address, network) } }

        fun route(): RouteSource = RouteSource.Resolved(real.second)

        fun links(vararg now: Pair<NetworkId, String>) {
            observationCount.value++
            linkAddresses.value = reported(now.toMap())
        }

        fun name(
            id: NetworkId,
            access: InternetAccess.Observed = CONFIRMED,
        ) {
            observationCount.value++
            state.value = NetworkState.Routable(id, access)
        }

        /** Where a socket bound to [bind] is: on the network that really carries its address, else on the one that gives it out. */
        fun spotOf(bind: PathKey): Pair<NetworkId, String>? {
            val address = listOf(FIRST, SECOND, TUNNEL).first { pathKeyOf(it, bind.port) == bind }
            return real.takeIf { it.second == address } ?: gives[address]?.let { it to address }
        }

        override fun close() = Unit

        private fun reported(of: Map<NetworkId, String>) =
            LinkAddresses.Reported(of.mapValues { (_, address) -> setOf(IpAddress(address).asLinkAddress()) })
    }

    /** What a connection came to: second sockets opened, moves made, the network its socket is on, and the bytes of an echo that came back. */
    private class Went(
        val sockets: Int,
        val moves: Int,
        val on: NetworkId?,
        val answered: Int,
    )

    private fun scene(
        links: Map<NetworkId, String> = mapOf(WIFI to FIRST),
        script: suspend CoroutineScope.(Device, VirtualPair) -> Unit,
    ): Went {
        lateinit var went: Went
        val device = Device(links)
        VirtualPair.with(
            scenarioOptions,
            openedOn = openedOn(PeerReach.OverANetwork, FirstPin.Default, device.heardSoFar(), device.heardSoFar(), pathKeyOf(FIRST, 0)),
        ) { pair ->
            try {
                serveEchoes(pair)
                val spots = hashMapOf<Int, Pair<NetworkId, String>>(pair.clientPort() to (WIFI to FIRST))
                pair.boundAt = { bind, port ->
                    device.spotOf(bind)?.let {
                        spots[port] = it
                        pathKeyOf(it.second, 0)
                    }
                }
                val feed =
                    pair.client.scope.feedNetwork(
                        device,
                        ClientFeed(pair.client.connection, pair.client.parts),
                        { device.route() },
                        OnMove.Migrate,
                        device.heardSoFar(),
                        coroutineContext.minusKey(Job),
                        pair.feedTimer,
                    ) { pathKeyOf(it, 0) }
                pair.runFor(1.seconds)
                script(device, pair)
                pair.runFor(3.seconds)
                val on = spots[pair.clientPort()]?.first
                val moves = pair.promotions
                // Sockets of networks the device has left carry nothing any more.
                pair.deadClientPorts += spots.filterValues { it != device.real }.keys
                var answered = 0
                // swallowed-cause-ok: a request that ends by an exception is one not answered, which the test reports with the network it ended on
                val asking = launch { answered = runCatching { pair.requestOnce(200, readWithin = 10.seconds) }.getOrDefault(-1) }
                pair.runUntil(within = 13.seconds) { asking.isCompleted }
                went = Went(spots.size - 1, moves, on, answered)
                feed.cancel()
            } finally {
                coroutineContext.cancelChildren()
            }
        }
        return went
    }

    private fun Went.expect(
        moves: Int,
        on: NetworkId,
    ) {
        assertEquals(on, this.on, "ends on the network named last")
        assertEquals(moves, this.moves, "moves")
        assertEquals(moves, sockets, "sockets")
        assertEquals(200, answered)
    }

    /** Wi-Fi keeps its address and loses its internet; Android makes cellular, up beside it, the default. */
    @Test
    fun wifiWithoutInternetBesideCellularIsLeftForCellular() =
        scene(links = mapOf(WIFI to FIRST, CELL to SECOND)) { device, pair ->
            device.gives[SECOND] = CELL
            device.name(WIFI, InternetAccess.Observed.Pending)
            pair.runFor(500.milliseconds)
            device.real = CELL to SECOND
            device.name(CELL)
        }.expect(1, CELL)

    /** Wi-Fi is lifted off the default route for cellular, which comes up only then, and later named again: one move each way. */
    @Test
    fun theDefaultRouteLiftedToCellularAndBackIsFollowedBothWays() =
        scene { device, pair ->
            device.name(WIFI, InternetAccess.Observed.Pending)
            pair.runFor(300.milliseconds)
            device.gives[SECOND] = CELL
            device.links(WIFI to FIRST, CELL to SECOND)
            pair.runFor(50.milliseconds)
            device.real = CELL to SECOND
            device.name(CELL, InternetAccess.Observed.Pending)
            pair.runFor(50.milliseconds)
            device.name(CELL)
            pair.runFor(2.seconds)
            device.real = WIFI to FIRST
            device.name(WIFI)
        }.expect(2, WIFI)

    /**
     * A tunnel that leaves the peer out comes up over Wi-Fi, Wi-Fi is replaced below it by one that gives out the same address, and the
     * tunnel goes: the socket is on the address of the Wi-Fi that replaced the first, which is the network named in the end. One move.
     */
    @Test
    fun aSplitTunnelOverAWifiThatIsReplacedBelowItEndsOnTheNewWifiWithOneMove() =
        scene { device, pair ->
            device.links(WIFI to FIRST, TUNNEL_NET to TUNNEL)
            device.name(TUNNEL_NET)
            pair.runFor(1.seconds)
            device.gives[FIRST] = WIFI_AGAIN
            device.real = WIFI_AGAIN to FIRST
            device.links(WIFI_AGAIN to FIRST, TUNNEL_NET to TUNNEL)
            pair.runFor(1.seconds)
            device.links(WIFI_AGAIN to FIRST)
            device.name(WIFI_AGAIN)
        }.expect(1, WIFI_AGAIN)

    /** Wi-Fi comes and goes thirty times, faster than a move lands and slower: the connection ends on the network named last, answering. */
    @Test
    fun thirtySwingsOfTheDefaultRouteLeaveTheConnectionOnTheNetworkNamedLast() {
        for (every in listOf(5, 20, 40, 61, 70, 100, 150, 400)) {
            val went =
                scene(links = mapOf(WIFI to FIRST, CELL to SECOND)) { device, pair ->
                    device.gives[SECOND] = CELL
                    repeat(30) {
                        if (it % 2 == 0) {
                            device.real = CELL to SECOND
                            device.name(CELL)
                        } else {
                            device.real = WIFI to FIRST
                            device.name(WIFI)
                        }
                        pair.runFor(every.milliseconds)
                    }
                }
            assertEquals(WIFI, went.on, "every $every ms: the network named last")
            assertEquals(true, went.moves <= 30, "every $every ms: ${went.moves} moves for 30 changes")
            assertEquals(200, went.answered, "every $every ms: the request")
        }
    }

    private companion object {
        const val FIRST = "127.0.0.1"
        const val SECOND = "127.0.0.4"
        const val TUNNEL = "127.0.0.5"
        val CONFIRMED = InternetAccess.Observed.Confirmed
        val WIFI = NetworkId.Link(NetworkKind.Wifi, 1L)
        val WIFI_AGAIN = NetworkId.Link(NetworkKind.Wifi, 7L)
        val CELL = NetworkId.Link(NetworkKind.Cellular, 2L)
        val TUNNEL_NET = NetworkId.Link(NetworkKind.Vpn(setOf(NetworkKind.Wifi)), 9L)
    }
}
