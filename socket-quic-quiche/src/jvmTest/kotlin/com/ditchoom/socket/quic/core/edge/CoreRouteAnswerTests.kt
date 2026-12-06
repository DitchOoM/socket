package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.InternetAccess
import com.ditchoom.socket.transport.NetworkId
import com.ditchoom.socket.transport.NetworkKind
import com.ditchoom.socket.NetworkMonitor
import com.ditchoom.socket.NetworkState
import com.ditchoom.socket.quic.NetworkMonitorSource
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.RouteSource
import com.ditchoom.socket.quic.UdpSocketChannelFactory
import com.ditchoom.socket.testkit.flight.recordedBlocking
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A herd of connects to one peer probes the route to it once: each probe opens and closes a socket on the one setup
 * lane, and where the system makes a bind slow (about 10 ms on WSL2's mirrored network) a herd of 1,024 that probes
 * once each spends its 30 s deadlines in the probes and the tail of the herd never sends. A probe's answer serves a
 * connect that asked for the lane before the probe began, on the network the probe saw; a connect that asked later,
 * or a network that changed since, probes again.
 *
 * The order is forced, not raced: the connects ask while the lane is held, so every ask precedes every probe.
 */
class CoreRouteAnswerTests {
    @Test
    fun connectsThatAskedTogetherProbeTheRouteToTheirPeerOnce() =
        recordedBlocking {
            withCoreServer(onConnection = { awaitCancellation() }) { server ->
                val probes = AtomicInteger()
                val probe: suspend (UdpSocketChannelFactory) -> RouteSource = { route ->
                    probes.incrementAndGet()
                    route.routeSourceAddress()
                }
                val clients =
                    withLaneHeld {
                        // Undispatched: by the time async returns, the connect has asked for the held lane.
                        List(HERD) { async(start = CoroutineStart.UNDISPATCHED) { connectCore(server.port, routeSource = probe) } }
                    }
                val connected = withTimeout(HANG_GUARD) { clients.awaitAll() }
                connected.forEach { it.connection.closeNow(QuicError.NoError) }
                assertEquals(HERD, connected.size)
                assertEquals(1, probes.get(), "$HERD connects that asked for the lane before any probe probed the route ${probes.get()} times")
            }
        }

    @Test
    fun aConnectThatAskedAfterTheProbeBeganProbesAgain() =
        recordedBlocking {
            withCoreServer(onConnection = { awaitCancellation() }) { server ->
                val probes = AtomicInteger()
                val probe: suspend (UdpSocketChannelFactory) -> RouteSource = { route ->
                    probes.incrementAndGet()
                    route.routeSourceAddress()
                }
                val first = withTimeout(HANG_GUARD) { connectCore(server.port, routeSource = probe) }
                val second = withTimeout(HANG_GUARD) { connectCore(server.port, routeSource = probe) }
                first.connection.closeNow(QuicError.NoError)
                second.connection.closeNow(QuicError.NoError)
                assertEquals(2, probes.get(), "a connect that asked after the last probe began was answered by it")
            }
        }

    @Test
    fun aNetworkThatChangedSinceTheProbeIsProbedAgain() =
        recordedBlocking {
            withCoreServer(onConnection = { awaitCancellation() }) { server ->
                val monitor = Monitor()
                val options = coreTestOptions.copy(networkMonitor = NetworkMonitorSource.Supplied(monitor))
                val probes = AtomicInteger()
                val probe: suspend (UdpSocketChannelFactory) -> RouteSource = { route ->
                    // The network moves right after the first probe read it: the second connect's turn sees another.
                    if (probes.incrementAndGet() == 1) monitor.state.value = CELLULAR
                    route.routeSourceAddress()
                }
                val clients =
                    withLaneHeld {
                        List(2) {
                            async(start = CoroutineStart.UNDISPATCHED) {
                                connectCore(server.port, options = options, routeSource = probe)
                            }
                        }
                    }
                val connected = withTimeout(HANG_GUARD) { clients.awaitAll() }
                connected.forEach { it.connection.closeNow(QuicError.NoError) }
                assertEquals(2, probes.get(), "a connect whose network changed after the probe was answered by it")
            }
        }

    /**
     * The storm the cross-stack benchmark found, on real sockets: [STORM] concurrent connects to one peer, where a route
     * probe blocks the lane for [SLOW_PROBE] as a bind does on WSL2's mirrored network. Probed once each, the herd needs
     * [STORM] times that, past every deadline; probed once, every connect sends and connects.
     */
    @Test
    fun aStormOfConnectsToOnePeerAllConnectWhereARouteProbeIsSlow() =
        recordedBlocking {
            withCoreServer(onConnection = { awaitCancellation() }) { server ->
                val probes = AtomicInteger()
                val probe: suspend (UdpSocketChannelFactory) -> RouteSource = { route ->
                    probes.incrementAndGet()
                    Thread.sleep(SLOW_PROBE.inWholeMilliseconds)
                    route.routeSourceAddress()
                }
                val outcomes =
                    List(STORM) {
                        async(Dispatchers.Default) {
                            runCatching { connectCore(server.port, timeout = STORM_TIMEOUT, routeSource = probe) }
                        }
                    }.awaitAll()
                outcomes.forEach { outcome -> outcome.onSuccess { it.connection.closeNow(QuicError.NoError) } }
                val failed = outcomes.mapNotNull { it.exceptionOrNull() }
                assertEquals(
                    emptyList(),
                    failed.take(3).map { it.toString() },
                    "${failed.size} of $STORM concurrent connects failed, after ${probes.get()} route probes of $SLOW_PROBE each",
                )
            }
        }

    private class Monitor : NetworkMonitor {
        override val state = MutableStateFlow<NetworkState>(WIFI)

        override fun close() = Unit
    }

    private companion object {
        const val HERD = 8
        const val STORM = 256
        val SLOW_PROBE = 40.milliseconds

        /** A fifth of what [STORM] probes of [SLOW_PROBE] take one after another. */
        val STORM_TIMEOUT = 2.seconds
        val HANG_GUARD = 30.seconds
        val WIFI: NetworkState = NetworkState.Routable(NetworkId.Link(NetworkKind.Wifi, 1L), InternetAccess.Unobserved)
        val CELLULAR: NetworkState = NetworkState.Routable(NetworkId.Link(NetworkKind.Cellular, 2L), InternetAccess.Unobserved)
    }
}
