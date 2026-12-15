@file:OptIn(ExperimentalSansIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.transport.network

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.network.ScriptedNetworkMonitor
import com.ditchoom.network.networkMonitorScript
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.ExperimentalSansIoApi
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
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** [withNetworkMonitor] on a config: only a session's waits change. */
class WithNetworkMonitorTests {
    private val wifi: NetworkId = NetworkId.Link(NetworkKind.Wifi, 1)
    private val cellular: NetworkId = NetworkId.Link(NetworkKind.Cellular, 2)
    private val onWifi = NetworkState.Routable(wifi, InternetAccess.Observed.Confirmed)
    private val onCellular = NetworkState.Routable(cellular, InternetAccess.Observed.Confirmed)

    private class TestClock(
        private val scheduler: TestCoroutineScheduler,
    ) : Clock {
        override fun now(): Nanos = Nanos(scheduler.currentTime * 1_000_000L)

        override suspend fun sleepUntil(time: Nanos) {
            val ms = (time.raw - now().raw + 999_999L) / 1_000_000L
            if (ms > 0) delay(ms)
        }
    }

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

    /** Fails every dial and waits as [config]'s redial hints say, as a socket transport does. */
    private class Dialing(
        override val clock: Clock,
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

    private val slow = Reconnect.with { _, _, now -> ReconnectDecision.retryAt(Nanos(now.raw + 30_000_000_000L)) }

    @Test
    fun aSessionOnTheConfigRedialsAtOnceWhenTheNetworkChanges() =
        runTest {
            val monitor = ScriptedNetworkMonitor(networkMonitorScript(initialState = onWifi) { after(5.seconds) { state(onCellular) } })
            monitor.playIn(backgroundScope)
            val transport = Dialing(TestClock(testScheduler), TransportConfig.Default.withNetworkMonitor { monitor })
            backgroundScope.launch { Session(Quiet, Limits.Default, slow).runOn(transport) }
            advanceTimeBy(20.seconds)
            runCurrent()
            assertEquals(listOf(0L, 5_000L), transport.dialsAt.take(2), "the path changed at 5 s, the plan said 30 s")
        }

    @Test
    fun withoutTheMonitorTheSessionRedialsOnItsPlanAlone() =
        runTest {
            val transport = Dialing(TestClock(testScheduler), TransportConfig.Default)
            backgroundScope.launch { Session(Quiet, Limits.Default, slow).runOn(transport) }
            advanceTimeBy(40.seconds)
            runCurrent()
            assertEquals(listOf(0L, 30_000L), transport.dialsAt.take(2))
        }

    @Test
    fun theMonitorIsNotAskedForUntilASessionWaits() {
        val config = TransportConfig.Default.withNetworkMonitor { error("never asked: nothing waited") }
        assertEquals("NetworkMonitor", config.redialHints.toString())
    }
}
