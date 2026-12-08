@file:OptIn(ExperimentalSansIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.socket.network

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
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Want
import com.ditchoom.socket.InternetAccess
import com.ditchoom.socket.NetworkState
import com.ditchoom.socket.ScriptedNetworkMonitor
import com.ditchoom.socket.networkMonitorScript
import com.ditchoom.socket.transport.NetworkId
import com.ditchoom.socket.transport.NetworkKind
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
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

/** [withNetworkMonitor] on a transport that knows nothing of the network: only its waits change. */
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

    /** Fails every dial and keeps the default `idle`: a plain backoff. */
    private class Unaware(
        override val clock: Clock,
    ) : Transport {
        val dialsAt = ArrayList<Long>()

        override suspend fun run(session: Driven): Failure {
            dialsAt += clock.now().raw / 1_000_000L
            return End.Lost(LossKind.Other)
        }

        override fun toString(): String = "Unaware"
    }

    private val slow = Reconnect.with { _, _, now -> ReconnectDecision.retryAt(Nanos(now.raw + 30_000_000_000L)) }

    @Test
    fun aTransportThatKnowsNoNetworkRedialsAtOnceWhenTheNetworkChanges() =
        runTest {
            val monitor = ScriptedNetworkMonitor(networkMonitorScript(initialState = onWifi) { after(5.seconds) { state(onCellular) } })
            monitor.playIn(backgroundScope)
            val inner = Unaware(TestClock(testScheduler))
            val wrapped = inner.withNetworkMonitor { monitor }
            backgroundScope.launch { Session(Quiet, Limits.Default, slow).runOn(wrapped) }
            advanceTimeBy(20.seconds)
            runCurrent()
            assertEquals(listOf(0L, 5_000L), inner.dialsAt.take(2), "the path changed at 5 s, the plan said 30 s")
        }

    @Test
    fun theWrapperIsTheInnerTransportInEveryOtherWay() =
        runTest {
            val inner = Unaware(TestClock(testScheduler))
            val wrapped = inner.withNetworkMonitor { error("never asked: nothing waited") }
            assertSame(inner.clock, wrapped.clock)
            assertEquals("Unaware+NetworkMonitor", wrapped.toString())
        }
}
