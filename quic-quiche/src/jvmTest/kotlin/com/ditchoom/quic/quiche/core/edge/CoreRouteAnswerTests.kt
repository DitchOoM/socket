package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.UdpSocketChannelFactory
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A storm of connects to one peer probes the route to it once, not once each: each probe opens and binds a socket on the
 * one setup lane, and where the system makes a bind slow (about 10 ms on WSL2's mirrored network) a storm of 1,024
 * that probes once each spends its 30 s deadlines in its probes, and its tail ends as never sent. Which connects share
 * a probe is [RouteAnswersTests]' to pin down; here it is real sockets end to end.
 */
class CoreRouteAnswerTests {
    /**
     * [STORM] connects that all asked while the lane was held by another connect's probe: the first of them to have the lane probes,
     * and the rest take its answer. The order is forced and the probes are counted, so no outcome depends on how long a probe or a
     * handshake takes.
     */
    @Test
    fun aStormOfConnectsToOnePeerProbesItsRouteOnceAndAllConnect() =
        recordedBlocking {
            withCoreServer(realClock, onConnection = { awaitCancellation() }) { server ->
                val laneHeld = CompletableDeferred<Unit>()
                val letLaneGo = CountDownLatch(1)
                // A probe of its own, so the storm cannot take its answer. It blocks the lane's thread, as a slow bind does.
                val holding: suspend (UdpSocketChannelFactory) -> RouteSource = { route ->
                    laneHeld.complete(Unit)
                    letLaneGo.await()
                    route.routeSourceAddress()
                }
                val probes = AtomicInteger()
                val probe: suspend (UdpSocketChannelFactory) -> RouteSource = { route ->
                    probes.incrementAndGet()
                    route.routeSourceAddress()
                }
                val holder =
                    async(
                        Dispatchers.Default,
                    ) { connectCore(realClock, server.port, timeout = HANG_GUARD, routeSource = holding, loops = realClock.loops) }
                val storm =
                    try {
                        laneHeld.await()
                        // Undispatched: each has asked, and waits for the lane, when its async returns.
                        List(STORM) {
                            async(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
                                connectCore(realClock, server.port, timeout = HANG_GUARD, routeSource = probe, loops = realClock.loops)
                            }
                        }
                    } finally {
                        letLaneGo.countDown()
                    }
                (storm.awaitAll() + holder.await()).forEach { it.connection.closeNow(QuicError.NoError) }
                assertEquals(1, probes.get(), "route probes of $STORM connects that asked before the first of them probed")
            }
        }

    @Test
    fun aConnectAfterAnotherConnectedProbesTheRouteAgain() =
        recordedBlocking {
            withCoreServer(realClock, onConnection = { awaitCancellation() }) { server ->
                val probes = AtomicInteger()
                val probe: suspend (UdpSocketChannelFactory) -> RouteSource = { route ->
                    probes.incrementAndGet()
                    route.routeSourceAddress()
                }
                val first = withTimeout(HANG_GUARD) { connectCore(realClock, server.port, routeSource = probe, loops = realClock.loops) }
                val second = withTimeout(HANG_GUARD) { connectCore(realClock, server.port, routeSource = probe, loops = realClock.loops) }
                first.connection.closeNow(QuicError.NoError)
                second.connection.closeNow(QuicError.NoError)
                assertEquals(2, probes.get(), "a connect that asked after the last probe began was answered by it")
            }
        }

    private companion object {
        const val STORM = 32
        val HANG_GUARD = 60.seconds
    }
}
