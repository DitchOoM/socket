@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkMonitorScript
import com.ditchoom.network.NetworkMonitorScriptBuilder
import com.ditchoom.network.NetworkState
import com.ditchoom.network.ScriptedNetworkMonitor
import com.ditchoom.network.canRouteOffLink
import com.ditchoom.network.networkId
import com.ditchoom.network.networkMonitorScript
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureFacts
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Rejected
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecision
import com.ditchoom.sansio.Redial
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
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
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A session's redials against the network, in virtual time: [NetworkRedial] over a [ScriptedNetworkMonitor] playing a
 * [NetworkMonitorScript], the real [Session] and its default [Reconnect]. No sockets.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkRedialTests {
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

    private val lost = End.Lost(LossKind.Other)

    /** A transport whose dials all fail, at the times (ms) it is asked; its waits go through [NetworkRedial]. */
    private inner class Failing(
        private val clockOf: TestClock,
        private val redials: NetworkRedial,
        private val watch: Watch,
        private val answer: Failure = lost,
    ) : Transport {
        override val memory: BufferFactory = BufferFactory.managed()

        val dialsAt = ArrayList<Long>()
        override val clock: Clock get() = clockOf

        override suspend fun run(session: Driven): Failure {
            dialsAt += clockOf.now().raw / 1_000_000L
            return answer
        }

        override suspend fun idle(
            until: Nanos,
            redial: Redial,
        ) = redials.idle(clockOf, until, redial, watch)
    }

    private fun TestScope.runFailing(
        script: NetworkMonitorScript,
        reconnect: Reconnect = Reconnect.Default,
        network: (NetworkMonitor) -> suspend () -> NetworkMonitor = { m -> { m } },
        watch: Watch = Watch.Off,
        answer: Failure = lost,
    ): Failing {
        val monitor = ScriptedNetworkMonitor(script)
        monitor.playIn(backgroundScope)
        val transport = Failing(TestClock(testScheduler), NetworkRedial(network(monitor)), watch, answer)
        backgroundScope.launch { Session(Quiet, Limits.Default, reconnect).runOn(transport) }
        return transport
    }

    private fun script(block: NetworkMonitorScriptBuilder.() -> Unit) = networkMonitorScript(initialState = onWifi, block = block)

    private fun Failing.firstDialAfter(ms: Long): Long = dialsAt.first { it >= ms }

    @Test
    fun aTunnelOfTenMinutesThenOnlineRedialsWithinTheHintPace() =
        runTest {
            val script =
                script {
                    after(2.seconds) { state(NetworkState.Offline) }
                    after(10.minutes) { state(onWifi) }
                }
            val back = 602.seconds.inWholeMilliseconds
            val withHints = runFailing(script)
            // The same tunnel with no monitor: the plan alone, which has backed off to its slowest by then.
            val plain = runFailing(script, network = { { NetworkMonitor.AlwaysAvailable } })
            advanceTimeBy(15.minutes)
            runCurrent()
            val redialed = withHints.firstDialAfter(back) - back
            val unaided = plain.firstDialAfter(back) - back
            assertTrue(redialed <= 1_000, "redialled $redialed ms after the network returned")
            val tunnel = withHints.dialsAt.filter { it in 2_000 until back }
            assertTrue(tunnel.size <= 22, "${tunnel.size} dials in the tunnel: one per offline pace")
            assertTrue(unaided > redialed, "the plain backoff redialled after $unaided ms")
            println("tunnel: $redialed ms after the network returned with hints, $unaided ms with the plain backoff")
        }

    /** The system says that a login page is in the way, then, on the same network, that the internet answers: the session dials at that moment. */
    @Test
    fun aLoginPageThatLetsUsThroughIsDialedAtOnce() =
        runTest {
            val behindALoginPage =
                NetworkState.Routable(wifi, InternetAccess.Observed.Blocked(com.ditchoom.network.BlockReason.CaptivePortal))
            val slow = Reconnect.with { _, _, now -> ReconnectDecision.retryAt(Nanos(now.raw + 600_000_000_000L)) }
            val t =
                runFailing(
                    script {
                        after(1.seconds) { state(behindALoginPage) }
                        after(90.seconds) { state(onWifi) }
                    },
                    reconnect = slow,
                )
            advanceTimeBy(5.minutes)
            runCurrent()
            assertEquals(listOf(0L, 91_000L), t.dialsAt)
        }

    /** What answers with a wrong certificate: a login page, on this network. */
    private object LoginPage : Rejected, FailureFacts {
        override val state: FailureFacts.State get() = FailureFacts.State.NeverOpened
        override val cause: FailureFacts.Cause get() = FailureFacts.Cause.Trust
        override val retry: FailureFacts.Retry get() = FailureFacts.Retry.OnNetworkChange
    }

    /** The first dial after [ms], and how long the session waited after it. */
    private fun Failing.waitAfterTheDialAt(ms: Long): Long = dialsAt.first { it > ms } - ms

    /**
     * A login page in the way for twenty minutes, then the route is lost and comes back: on the same network the page is still there, so the
     * wait goes on where it was; on another network it starts afresh.
     */
    @Test
    fun aRouteThatComesBackOnTheSameNetworkDoesNotStartTheWaitForALoginPageAfresh() =
        runTest {
            fun away(back: NetworkState) =
                script {
                    after(20.minutes) { state(NetworkState.Offline) }
                    after(20.seconds) { state(back) }
                }
            val back = (20.minutes + 20.seconds).inWholeMilliseconds
            val same = runFailing(away(onWifi), answer = LoginPage)
            val another = runFailing(away(onCellular), answer = LoginPage)
            advanceTimeBy(40.minutes)
            runCurrent()
            assertTrue(back in same.dialsAt && back in another.dialsAt, "both dial as the route comes back")
            val onTheSame = same.waitAfterTheDialAt(back)
            val onAnother = another.waitAfterTheDialAt(back)
            assertTrue(onTheSame >= 5.minutes.inWholeMilliseconds, "the same network: $onTheSame ms")
            assertTrue(onAnother <= 1.minutes.inWholeMilliseconds, "another network: $onAnother ms")
        }

    @Test
    fun wifiToCellularWhileWaitingDialsAtOnceNotAtTheBackoff() =
        runTest {
            val slow = Reconnect.with { _, _, now -> ReconnectDecision.retryAt(Nanos(now.raw + 30_000_000_000L)) }
            val t =
                runFailing(
                    script { after(5.seconds) { state(onCellular) } },
                    reconnect = slow,
                )
            advanceTimeBy(20.seconds)
            runCurrent()
            assertEquals(5_000L, t.dialsAt.first { it > 0 }, "the path changed at 5 s, the plan said 30 s")
        }

    @Test
    fun everySessionThatWaitsOnOneTransportHearsTheChange() =
        runTest {
            val monitor = ScriptedNetworkMonitor(script { after(5.seconds) { state(onCellular) } })
            monitor.playIn(backgroundScope)
            val transport = Failing(TestClock(testScheduler), NetworkRedial { monitor }, Watch.Off)
            val slow = Reconnect.with { _, _, now -> ReconnectDecision.retryAt(Nanos(now.raw + 30_000_000_000L)) }
            repeat(3) { backgroundScope.launch { Session(Quiet, Limits.Default, slow).runOn(transport) } }
            advanceTimeBy(20.seconds)
            runCurrent()
            assertEquals(listOf(0L, 0L, 0L, 5_000L, 5_000L, 5_000L), transport.dialsAt)
        }

    @Test
    fun fiftyFlapsInFiveSecondsAreAtMostOneHintedDialASecond() =
        runTest {
            val t =
                runFailing(
                    script {
                        repeat(50) { i -> after(100.milliseconds) { state(if (i % 2 == 0) NetworkState.Offline else onWifi) } }
                    },
                    reconnect = Reconnect.Default.withBudget(1000, 1.minutes),
                )
            advanceTimeBy(30.seconds)
            runCurrent()
            val inBurst = t.dialsAt.count { it in 1..5_100 }
            assertTrue(inBurst <= 7, "$inBurst dials in the burst")
        }

    @Test
    fun whatTheMonitorSaysWhileASessionWaitsIsToldToTheObserverOnce_perChange() =
        runTest {
            val seen = ArrayList<NetworkChanged>()
            val watch = Watch.of(Observer { if (it is NetworkChanged) seen += it }, DrainStart { it.drain() })
            runFailing(
                script {
                    after(2.seconds) { state(NetworkState.Offline) }
                    after(1.minutes) { state(onCellular) }
                },
                watch = watch,
            )
            advanceTimeBy(5.minutes)
            runCurrent()
            assertEquals(listOf(onWifi, NetworkState.Offline, onCellular), seen.map { it.state }, "every wait hears the state again")
            assertEquals(listOf(Level.Info, Level.Warning, Level.Info), seen.map { it.level })
        }

    @Test
    fun aMonitorThatSaysOfflineIsStillTriedAtTheOfflinePace() =
        runTest {
            val t = runFailing(script { after(1.seconds) { state(NetworkState.Offline) } })
            advanceTimeBy(5.minutes)
            runCurrent()
            val gaps = t.dialsAt.drop(2).zipWithNext { a, b -> b - a }
            assertTrue(gaps.isNotEmpty() && gaps.all { it in 29_000..31_000 }, "offline dials every 30 s: $gaps")
        }

    @Test
    fun aMonitorThatSaysOnlineButIsWrongCostsOneDialPerChange() =
        runTest {
            val t = runFailing(script { after(3.seconds) { state(onCellular) } }, reconnect = Reconnect.Default)
            advanceTimeBy(1.minutes)
            runCurrent()
            assertEquals(1, t.dialsAt.count { it == 3_000L }, "one dial at the change, none extra")
        }

    @Test
    fun noMonitorMeansTheFixedBackoffAndTheMonitorIsNeverAsked() =
        runTest {
            var asked = 0
            val t =
                runFailing(
                    script { after(5.seconds) { state(onCellular) } },
                    network = { { NetworkMonitor.AlwaysAvailable.also { asked++ } } },
                )
            advanceTimeBy(20.seconds)
            runCurrent()
            assertTrue(t.dialsAt.none { it == 5_000L }, "no hint: the plan alone ${t.dialsAt}")
            assertEquals(1, asked, "asked once, then remembered")
        }

    @Test
    fun aMonitorThatCannotBeHadMeansAPlainBackoff() =
        runTest {
            var asked = 0
            val t =
                runFailing(
                    script { after(5.seconds) { state(onCellular) } },
                    network = {
                        {
                            asked++
                            error("ACCESS_NETWORK_STATE removed")
                        }
                    },
                )
            advanceTimeBy(20.seconds)
            runCurrent()
            assertTrue(t.dialsAt.size > 3, "the session kept redialling: ${t.dialsAt}")
            assertEquals(1, asked)
        }

    @Test
    fun aSessionWhoseLinkNeverEndsNeverAsksForTheMonitor() =
        runTest {
            var asked = 0
            val clock = TestClock(testScheduler)
            val redials =
                NetworkRedial {
                    asked++
                    NetworkMonitor.AlwaysAvailable
                }
            val forever = CompletableDeferred<Failure>()
            val transport =
                object : Transport {
                    override val memory: BufferFactory = BufferFactory.managed()

                    override val clock: Clock get() = clock

                    override suspend fun idle(
                        until: Nanos,
                        redial: Redial,
                    ) = redials.idle(clock, until, redial, Watch.Off)

                    override suspend fun run(session: Driven): Failure = forever.await()
                }
            backgroundScope.launch { Session(Quiet, Limits.Default, Reconnect.Default).runOn(transport) }
            advanceTimeBy(1.minutes)
            assertEquals(0, asked)
        }

    // ── a recorded walk, replayed ───────────────────────────────────────────────────────────────────────────────────

    /** One transition of a recording: milliseconds from the start, and the state it became. */
    private class Step(
        val atMs: Long,
        val state: NetworkState,
    )

    /**
     * Wi-Fi to cellular and back, twelve times over eleven hours: a phone's walk, from a device capture (timing and
     * network kind only; every link number is renumbered).
     */
    private val walkFlaps =
        listOf(
            387_869L to onCellular,
            390_613L to onWifi,
            11_832_790L to onCellular,
            11_846_642L to onWifi,
            11_933_765L to onCellular,
            22_681_456L to onWifi,
            22_768_405L to onCellular,
            22_789_935L to onWifi,
            42_165_786L to onCellular,
            42_208_231L to onWifi,
            42_600_947L to onCellular,
            42_641_961L to onWifi,
        ).map { Step(it.first, it.second) }

    /** Two losses of every network on cellular: 273 ms and 192 ms with no network, then validation (0.9 s, 1.1 s). */
    private val walkOutages =
        listOf(
            Step(10_000, NetworkState.Offline),
            Step(10_273, NetworkState.Routable(cellular, InternetAccess.Observed.Pending)),
            Step(11_100, onCellular),
            Step(60_000, NetworkState.Offline),
            Step(60_192, NetworkState.Routable(cellular, InternetAccess.Observed.Pending)),
            Step(61_500, onCellular),
        )

    /**
     * A session whose link lives on the network it dialled from and dies when that network changes or goes. How long it was
     * without a link, in ms, summed over the recording; and how many dials.
     */
    private class Walked(
        val downMs: Long,
        val dials: Int,
    )

    private fun TestScope.walk(
        initial: NetworkState,
        steps: List<Step>,
        network: (NetworkMonitor) -> suspend () -> NetworkMonitor,
    ): () -> Walked {
        val script =
            networkMonitorScript(initialState = initial) {
                var at = 0L
                for (s in steps) {
                    after((s.atMs - at).milliseconds) { state(s.state) }
                    at = s.atMs
                }
            }
        val monitor = ScriptedNetworkMonitor(script)
        monitor.playIn(backgroundScope)
        val clock = TestClock(testScheduler)
        val redials = NetworkRedial(network(monitor))
        val virtual = VirtualClock()
        var down = 0L
        var lostAt = 0L
        var dials = 0
        val transport =
            object : Transport {
                override val memory: BufferFactory = BufferFactory.managed()

                override val clock: Clock get() = clock

                override suspend fun idle(
                    until: Nanos,
                    redial: Redial,
                ) = redials.idle(clock, until, redial, Watch.Off)

                override suspend fun run(session: Driven): Failure {
                    dials++
                    val seen = monitor.state.value
                    if (!seen.canRouteOffLink) return lost
                    down += clock.now().raw / 1_000_000L - lostAt
                    virtual.advanceTo(clock.now())
                    session.opened(LinkInfo.ByteStream, LaneWake { }, clock.now())
                    val harness = MachineHarness(session, virtual, 4096, 4096)
                    harness.room(4096)
                    harness.flush()
                    monitor.state.first { it.networkId != seen.networkId || !it.canRouteOffLink }
                    virtual.advanceTo(clock.now())
                    harness.end(lost)
                    lostAt = clock.now().raw / 1_000_000L
                    return lost
                }
            }
        backgroundScope.launch { Session(Quiet, Limits.Default, Reconnect.Default).runOn(transport) }
        return { Walked(down, dials) }
    }

    @Test
    fun aRecordedWalkReconnectsNoSlowerWithHintsThanWithout() =
        runTest {
            val replays = ArrayList<Triple<String, () -> Walked, () -> Walked>>()
            for ((name, initial, steps) in listOf(Triple("flaps", onWifi, walkFlaps), Triple("outages", onCellular, walkOutages))) {
                replays += Triple(name, walk(initial, steps) { m -> { m } }, walk(initial, steps) { { NetworkMonitor.AlwaysAvailable } })
            }
            advanceTimeBy(720.minutes)
            runCurrent()
            for ((name, hinted, plain) in replays) {
                val h = hinted()
                val p = plain()
                println(
                    "replay $name: without a link ${h.downMs} ms in ${h.dials} dials with hints; ${p.downMs} ms in ${p.dials} dials without",
                )
                assertTrue(h.downMs <= p.downMs, "$name: hints made it worse: ${h.downMs} vs ${p.downMs}")
            }
        }
}
