package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.RouteSource
import com.ditchoom.socket.quic.UdpSocketChannelFactory
import com.ditchoom.socket.testkit.flight.recordedBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A storm of connects to one peer probes the route to it once, not once each: each probe opens and binds a socket on the
 * one setup lane, and where the system makes a bind slow (about 10 ms on WSL2's mirrored network) a storm of 1,024
 * that probes once each spends its 30 s deadlines in its probes, and its tail ends as never sent. Which connects share
 * a probe is [RouteAnswersTests]' to pin down; here it is real sockets end to end.
 */
class CoreRouteAnswerTests {
    /**
     * [STORM] concurrent connects to one peer, where a route probe blocks the lane for [SLOW_PROBE] as a bind does on
     * WSL2's mirrored network. Probed once each, the storm needs [STORM] times that, past every deadline; sharing the
     * probe, every connect sends and connects.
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
                assertTrue(probes.get() <= STORM / 8, "$STORM concurrent connects probed the route ${probes.get()} times")
            }
        }

    @Test
    fun aConnectAfterAnotherConnectedProbesTheRouteAgain() =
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

    private companion object {
        const val STORM = 32
        val SLOW_PROBE = 100.milliseconds

        /** Under half of what [STORM] probes of [SLOW_PROBE] take one after another. */
        val STORM_TIMEOUT = 1500.milliseconds
        val HANG_GUARD = 30.seconds
    }
}
