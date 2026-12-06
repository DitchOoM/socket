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
import kotlin.time.TimeSource

/**
 * The lane's route answers: one probe serves every connect to its peer that asked before it began, on the network it
 * saw, through the same probe and monitor. Anything newer than the probe, or anything it did not see, probes again.
 * The asks are marks taken in the order a test names, so the order is the test's, not a scheduler's.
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
            val asked = List(HERD) { TimeSource.Monotonic.markNow() }
            val sources = asked.map { answers.routeFor(PEER, route, it, monitor, probe) }
            assertEquals(List(HERD) { RouteSource.Resolved(LOOPBACK) }, sources)
            assertEquals(1, probes, "$HERD connects that asked before any probe probed $probes times")
        }

    @Test
    fun aConnectThatAskedAfterTheProbeBeganProbesAgain() =
        recordedBlocking<Unit> {
            val answers = RouteAnswers()
            val route = route()
            answers.routeFor(PEER, route, TimeSource.Monotonic.markNow(), monitor, probe)
            answers.routeFor(PEER, route, TimeSource.Monotonic.markNow(), monitor, probe)
            assertEquals(2, probes)
        }

    @Test
    fun aNetworkThatChangedSinceTheProbeIsProbedAgain() =
        recordedBlocking<Unit> {
            val answers = RouteAnswers()
            val route = route()
            val first = TimeSource.Monotonic.markNow()
            val second = TimeSource.Monotonic.markNow()
            answers.routeFor(PEER, route, first, monitor, probe)
            monitor.state.value = CELLULAR
            answers.routeFor(PEER, route, second, monitor, probe)
            assertEquals(2, probes)
        }

    @Test
    fun anotherProbeOrMonitorOrPeerProbesItsOwn() =
        recordedBlocking<Unit> {
            val answers = RouteAnswers()
            val route = route()
            val asked = List(4) { TimeSource.Monotonic.markNow() }
            val other: suspend (UdpSocketChannelFactory) -> RouteSource = { probe(it) }
            answers.routeFor(PEER, route, asked[0], monitor, probe)
            answers.routeFor(PEER, route, asked[1], monitor, other)
            answers.routeFor(PEER, route, asked[2], Monitor(), probe)
            answers.routeFor(PEER.copy(port = PEER.port + 1), route, asked[3], monitor, probe)
            assertEquals(4, probes)
        }

    @Test
    fun aProbeThatResolvedNothingIsNotKept() =
        recordedBlocking<Unit> {
            val answers = RouteAnswers()
            val route = route()
            val asked = List(2) { TimeSource.Monotonic.markNow() }
            val unresolved: suspend (UdpSocketChannelFactory) -> RouteSource = {
                probes++
                RouteSource.Unresolved(RouteProbeFailure.SourceAddressUnknown)
            }
            answers.routeFor(PEER, route, asked[0], monitor, unresolved)
            answers.routeFor(PEER, route, asked[1], monitor, unresolved)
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
