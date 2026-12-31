package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkState
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecision
import com.ditchoom.sansio.Redial
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Want
import com.ditchoom.testkit.ScriptedNetworkMonitor
import com.ditchoom.testkit.networkMonitorScript
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.network.withNetworkMonitor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A reconnecting session over `WebSocket.over(TcpConnection.transport(Dial(host, port), config.withNetworkMonitor()), request)` redials when the network comes
 * back or changes, not when its backoff says: the WebSocket rung must pass `idle` to the rung below it, or the monitor
 * placed there is never heard. In virtual time, a [ScriptedNetworkMonitor] playing the network, no sockets.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WebSocketNetworkRedialTest {
    private val wifi = NetworkId.Link(NetworkKind.Wifi, 1)
    private val cellular = NetworkId.Link(NetworkKind.Cellular, 2)
    private val onWifi = NetworkState.Routable(wifi, InternetAccess.Observed.Confirmed)
    private val onCellular = NetworkState.Routable(cellular, InternetAccess.Observed.Confirmed)
    private val request = WsRequest("example.com", "/")

    private class TestClock(
        private val scheduler: TestCoroutineScheduler,
    ) : Clock {
        override fun now(): Nanos = Nanos(scheduler.currentTime * 1_000_000L)

        override suspend fun sleepUntil(time: Nanos) {
            val ms = (time.raw - now().raw + 999_999L) / 1_000_000L
            if (ms > 0) delay(ms)
        }
    }

    /** The machine of a session that only waits: nothing is written, the link is lost at once by the transport. */
    private object Quiet : MachineFactory {
        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine =
            object : Machine {
                override fun onBytes(
                    input: Inlet,
                    mark: Mark,
                    now: Nanos,
                ): Want = Want.More

                override fun onFlush(
                    out: Outlet,
                    now: Nanos,
                ): Next = Next.Idle

                override fun onEnd(
                    end: Failure,
                    now: Nanos,
                ) = Unit
            }

        override fun verdict(end: Failure): Failure = end
    }

    /**
     * A rung whose dials all fail, recording the times (ms) it is asked; it waits to dial again as a socket transport
     * built with [config] does, on the config's redial hints (socket 5.0: the network monitor rides the config).
     */
    private class Failing(
        override val clock: TestClock,
        private val config: TransportConfig,
    ) : Transport {
        override val memory: BufferFactory = BufferFactory.managed()

        val dialsAt = ArrayList<Long>()

        override suspend fun run(session: Driven): Failure {
            dialsAt += clock.now().raw / 1_000_000L
            return End.Lost(LossKind.Other)
        }

        override suspend fun idle(
            until: Nanos,
            redial: Redial,
        ) = config.redialHints.idle(clock, until, redial)
    }

    private val slow = Reconnect.with { _, _, now -> ReconnectDecision.retryAt(Nanos(now.raw + 600_000_000_000L)) }

    private fun TestScope.dial(
        monitor: suspend () -> NetworkMonitor,
        script: ScriptedNetworkMonitor?,
    ): Failing {
        script?.playIn(backgroundScope)
        val below = Failing(TestClock(testScheduler), TransportConfig.Default.withNetworkMonitor(monitor))
        val transport = WebSocket.over(below, request)
        backgroundScope.launch { Session(Quiet, Limits.Default, slow).runOn(transport) }
        return below
    }

    @Test
    fun aNetworkThatComesBackRedialsAtOnceNotAtTheBackoff() =
        runTest {
            val monitor =
                ScriptedNetworkMonitor(
                    networkMonitorScript(initialState = onWifi) {
                        after(1.seconds) { state(NetworkState.Offline) }
                        after(99.seconds) { state(onWifi) }
                    },
                )
            val t = dial({ monitor }, monitor)
            val plain = dial({ NetworkMonitor.AlwaysAvailable }, null)
            advanceTimeBy(15.minutes)
            runCurrent()
            val back = 100_000L
            val redialed = t.dialsAt.first { it >= back } - back
            assertTrue(redialed <= 1_000, "redialled $redialed ms after the network returned: ${t.dialsAt}")
            // The same outage without a monitor: the plan alone waits its ten minutes.
            assertTrue(plain.dialsAt.none { it in 1..599_999 }, "no monitor, no hint: ${plain.dialsAt}")
        }

    @Test
    fun wifiToCellularWhileWaitingDialsAtOnce() =
        runTest {
            val monitor = ScriptedNetworkMonitor(networkMonitorScript(initialState = onWifi) { after(5.seconds) { state(onCellular) } })
            val t = dial({ monitor }, monitor)
            advanceTimeBy(20.seconds)
            runCurrent()
            assertEquals(listOf(0L, 5_000L), t.dialsAt, "the path changed at 5 s, the plan said ten minutes")
        }
}
