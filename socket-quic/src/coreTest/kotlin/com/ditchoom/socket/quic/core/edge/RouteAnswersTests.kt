@file:OptIn(ExperimentalDatagramApi::class, InternalQuicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.flow.ExperimentalDatagramApi
import com.ditchoom.socket.InternetAccess
import com.ditchoom.socket.NetworkMonitor
import com.ditchoom.socket.NetworkState
import com.ditchoom.socket.quic.InternalQuicApi
import com.ditchoom.socket.quic.LocalEndpointSupport
import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.RouteProbeFailure
import com.ditchoom.socket.quic.RouteSource
import com.ditchoom.socket.quic.UdpSocketChannelFactory
import com.ditchoom.socket.quic.hostSockAddrLayout
import com.ditchoom.socket.testkit.flight.recordedBlocking
import com.ditchoom.socket.transport.NetworkId
import com.ditchoom.socket.transport.NetworkKind
import com.ditchoom.socket.udp.SocketAddressCodec
import com.ditchoom.socket.udp.UdpSocket
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The lane's route answers: one probe serves every connect to its peer that asked before it began, on the network it
 * saw, through the same probe and monitor. Anything newer than the probe, or anything it did not see, probes again.
 * An ask is marked when it is made, so the order of asks is the test's, not a scheduler's.
 */
class RouteAnswersTests {
    private val monitor = Monitor()
    private var probes = 0
    private val probe: suspend (UdpSocketChannelFactory) -> RouteSource = {
        probes++
        RouteSource.Resolved(LOOPBACK)
    }

    @Test
    fun connectsThatAskedBeforeTheProbeBeganShareItsAnswer() =
        recordedBlocking<Unit> {
            val answers = RouteAnswers()
            val route = route()
            val asks = List(HERD) { RouteAsk(monitor, probe) }
            val sources = asks.map { answers.routeFor(PEER, route, it) }
            assertEquals(List(HERD) { RouteSource.Resolved(LOOPBACK) }, sources)
            assertEquals(1, probes, "$HERD connects that asked before any probe probed $probes times")
        }

    @Test
    fun aConnectThatAskedAfterTheProbeBeganProbesAgain() =
        recordedBlocking<Unit> {
            val answers = RouteAnswers()
            val route = route()
            answers.routeFor(PEER, route, RouteAsk(monitor, probe))
            answers.routeFor(PEER, route, RouteAsk(monitor, probe))
            assertEquals(2, probes)
        }

    @Test
    fun aNetworkThatChangedSinceTheProbeIsProbedAgain() =
        recordedBlocking<Unit> {
            val answers = RouteAnswers()
            val route = route()
            val first = RouteAsk(monitor, probe)
            val second = RouteAsk(monitor, probe)
            answers.routeFor(PEER, route, first)
            monitor.state.value = CELLULAR
            answers.routeFor(PEER, route, second)
            assertEquals(2, probes)
        }

    @Test
    fun anotherProbeOrMonitorOrPeerProbesItsOwn() =
        recordedBlocking<Unit> {
            val answers = RouteAnswers()
            val route = route()
            val other: suspend (UdpSocketChannelFactory) -> RouteSource = { probe(it) }
            val asks = listOf(RouteAsk(monitor, probe), RouteAsk(monitor, other), RouteAsk(Monitor(), probe), RouteAsk(monitor, probe))
            answers.routeFor(PEER, route, asks[0])
            answers.routeFor(PEER, route, asks[1])
            answers.routeFor(PEER, route, asks[2])
            answers.routeFor(PEER.copy(port = PEER.port + 1), route, asks[3])
            assertEquals(4, probes)
        }

    @Test
    fun aProbeThatResolvedNothingIsNotKept() =
        recordedBlocking<Unit> {
            val answers = RouteAnswers()
            val route = route()
            val unresolved: suspend (UdpSocketChannelFactory) -> RouteSource = {
                probes++
                RouteSource.Unresolved(RouteProbeFailure.SourceAddressUnknown)
            }
            val asks = List(2) { RouteAsk(monitor, unresolved) }
            answers.routeFor(PEER, route, asks[0])
            answers.routeFor(PEER, route, asks[1])
            assertEquals(2, probes)
        }

    private suspend fun route() =
        UdpSocketChannelFactory(
            UdpSocket.resolve(LOOPBACK, PEER.port),
            SocketAddressCodec(hostSockAddrLayout),
            BufferFactory.Default,
            BufferFactory.Default,
            MAX_DATAGRAM,
            LocalEndpointSupport.Bindable,
        )

    private class Monitor : NetworkMonitor {
        override val state = MutableStateFlow<NetworkState>(WIFI)

        override fun close() = Unit
    }

    private companion object {
        const val HERD = 8
        const val LOOPBACK = "127.0.0.1"
        val PEER = PathKey(4, 4433, 0L, 0x7f000001L)
        val WIFI: NetworkState = NetworkState.Routable(NetworkId.Link(NetworkKind.Wifi, 1L), InternetAccess.Unobserved)
        val CELLULAR: NetworkState = NetworkState.Routable(NetworkId.Link(NetworkKind.Cellular, 2L), InternetAccess.Unobserved)
    }
}
