@file:OptIn(ExperimentalDatagramApi::class, InternalQuicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkState
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.quiche.LocalEndpointSupport
import com.ditchoom.quic.quiche.RouteProbeFailure
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.UdpSocketChannelFactory
import com.ditchoom.quic.quiche.hostSockAddrLayout
import com.ditchoom.quic.quiche.withPort
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.SocketAddressCodec
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The lane's route answers: one probe serves every connect to its peer that asked before it began, on the network it
 * saw, through the same probe and monitor. Anything newer than the probe, or anything it did not see, probes again.
 * An ask takes its turn when it is made, so the order of asks is the test's, not a scheduler's.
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

    /** One connect at each place around a probe, the order forced, and how many probes were made once it had its answer. */
    @Test
    fun theProbesMadeForAConnectAtEachPlaceAroundAnother() =
        recordedBlocking<Unit> {
            val answers = RouteAnswers(kept = 1)
            val route = route()
            val running = CompletableDeferred<Unit>()
            val mayAnswer = CompletableDeferred<Unit>()
            val held: suspend (UdpSocketChannelFactory) -> RouteSource = {
                probes++
                if (running.complete(Unit)) mayAnswer.await()
                RouteSource.Resolved(LOOPBACK)
            }

            suspend fun probesAfter(
                ask: RouteAsk,
                peer: PeerKey = PEER,
            ): Int {
                answers.routeFor(peer, route, ask)
                return probes
            }
            val first = RouteAsk(monitor, held)
            val askedBefore = RouteAsk(monitor, held)
            val probing = async { answers.routeFor(PEER, route, first) }
            running.await()
            val askedDuring = RouteAsk(monitor, held)
            mayAnswer.complete(Unit)
            probing.await()
            val askedAfter = RouteAsk(monitor, held)
            assertEquals(1, probes, "the first connect's own")
            assertEquals(1, probesAfter(askedBefore), "asked before the probe began: shares it")
            assertEquals(2, probesAfter(askedDuring), "asked while the probe ran: its own")
            assertEquals(2, probesAfter(askedAfter), "asked after that answer, before the second probe began: shares the second")
            assertEquals(3, probesAfter(RouteAsk(monitor, held)), "asked after every probe: its own")
            // Nothing expires by time: an answer goes when newer peers push it out.
            val pushedOut = RouteAsk(monitor, held)
            assertEquals(4, probesAfter(RouteAsk(monitor, held)))
            assertEquals(5, probesAfter(RouteAsk(monitor, held), PEER.withPort(PEER.port + 1)))
            assertEquals(6, probesAfter(pushedOut), "asked before the fourth probe began, whose answer another peer's pushed out: its own")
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
            val asks =
                listOf(
                    RouteAsk(monitor, probe),
                    RouteAsk(monitor, other),
                    RouteAsk(Monitor(), probe),
                    RouteAsk(monitor, probe),
                )
            answers.routeFor(PEER, route, asks[0])
            answers.routeFor(PEER, route, asks[1])
            answers.routeFor(PEER, route, asks[2])
            answers.routeFor(PEER.withPort(PEER.port + 1), route, asks[3])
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
            UdpSocket.resolve(Host(LOOPBACK), Port(PEER.port)).getOrElse { error("$it") },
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
        val PEER = PeerKey.v4(4433, 0x7f000001L)
        val WIFI: NetworkState = NetworkState.Routable(NetworkId.Link(NetworkKind.Wifi, 1L), InternetAccess.Unobserved)
        val CELLULAR: NetworkState = NetworkState.Routable(NetworkId.Link(NetworkKind.Cellular, 2L), InternetAccess.Unobserved)
    }
}
