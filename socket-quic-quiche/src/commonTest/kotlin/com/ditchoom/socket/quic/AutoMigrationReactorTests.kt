@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.ditchoom.socket.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.socket.NetworkMonitor
import com.ditchoom.socket.quic.sim.SimClock
import com.ditchoom.socket.quic.sim.SimNetworkMonitor
import com.ditchoom.socket.quic.trace.QuicTraceRecorder
import com.ditchoom.socket.quic.trace.TraceCapture
import com.ditchoom.socket.testkit.trace.TraceEvent
import com.ditchoom.socket.testkit.trace.TraceMigrationTrigger
import com.ditchoom.socket.transport.NetworkId
import com.ditchoom.socket.transport.NetworkKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Unit coverage for the [wireAutoMigration] reactor branches, isolated from any real backend.
 *
 * The end-to-end [QuicAutoMigrationTests] proves the happy path over a live quiche connection; here we
 * drive the reactor with a [RecordingQuicConnection] (which records [QuicScope.migrate] calls and
 * can be made to *suspend* inside one, exactly as the real connection does) and a scriptable
 * [SimNetworkMonitor], so every guard — the two non-automatic policies, the `AlwaysAvailable`
 * short-circuit, the `canRouteOffLink` filter, the `Unidentified` filter, the connect-time baseline,
 * repeated handoffs, the `Impossible`/`Failed` split, and the in-flight coalescing that makes a quiet
 * period unnecessary — is asserted deterministically with no network at all.
 *
 * Runs on every platform (no native lib), under [runTest] with an [UnconfinedTestDispatcher] so a
 * `networkId` change synchronously drives the collector and `migrate` bookkeeping before we assert.
 */
class AutoMigrationReactorTests {
    /**
     * How long the real connection survived after its probe was lost before `IdleTimeout` killed it,
     * on the 2026-08-23 walk. Any retry has to happen inside this window to be worth anything, so it
     * is the honest deadline for the assertion rather than a number chosen to make a test pass.
     */
    private val idleTimeoutInTheField = 30.seconds

    /**
     * The window the two cadence tests compare. Long enough that the backoff has reached its ceiling
     * inside the *second* one, so "fewer attempts later" is the schedule and not sampling noise.
     */
    private val observationWindow = 60.seconds

    /** How many further windows [retryingIsNotBoundedByACount] runs for. Virtual time, so it is free. */
    private val longRunWindows = 30

    private val wifi = NetworkId.Link(NetworkKind.Wifi, 1L)
    private val cellular = NetworkId.Link(NetworkKind.Cellular, 2L)
    private val ethernet = NetworkId.Link(NetworkKind.Ethernet, 3L)

    /**
     * How long after a move onto the standby link the connection must be back on a default link that
     * answers. The walk paid 62.7h; this is the scale of the silence detection that moved it off.
     */
    private val returnBound = 5.seconds

    private companion object {
        /** Far past any count a backing-off reactor reaches in these tests. */
        const val SPIN_GUARD = 100

        /** A validated probe's round trip on the migration sim's 60ms one-way link. */
        val ONE_RTT = 120.milliseconds

        /** What an unanswered probe costs before quiche abandons it (RFC 9000 §8.2.4: 3 x PTO, PTO floored near 1s). */
        val ABANDON_BUDGET = 3.seconds
    }

    /**
     * A [QuicScope] that records `migrate` calls and answers a scripted [MigrationResult].
     *
     * [gate] models the real connection's defining property: `migrate()` suspends until the driver
     * completes the path move ([JvmQuicConnection] awaits a `CompletableDeferred` the path-event drain
     * completes). When a test installs a gate, `migrate` parks on it — which is the only way to observe
     * what the reactor does while a migration is *in flight*.
     */
    private class RecordingQuicConnection(
        dispatcher: CoroutineContext,
        private val result: MigrationResult,
        /** The test scheduler's virtual clock, so [migrateTimes] and [trace] are on one timeline. */
        private val now: () -> Duration,
        /**
         * How long each `migrate` takes to answer: the path validation a real attempt waits out. Zero
         * keeps the instant answers the older tests were written against.
         */
        private val validation: Duration,
    ) : QuicScope {
        private val job = SupervisorJob()
        override val coroutineContext: CoroutineContext = dispatcher + job

        override suspend fun stats(): QuicStatsRead = QuicStatsRead.Ended

        /** No quiche connection behind this double; the reactor under test never reads identity. */
        override val identity: QuicConnectionIdentity =
            QuicConnectionIdentity(
                session = QuicSessionId("recording-session"),
                wire = QuicWireConnectionId.Known("recording-wire"),
            )

        val migrateArgs = mutableListOf<MigrationTarget>()
        val migrateCount: Int get() = migrateArgs.size

        /** When each default-route `migrate` began, on the test's virtual clock. */
        val migrateTimes = mutableListOf<Duration>()

        /** Everything the reactor recorded, standby moves included: the timeline a failure prints. */
        val trace = mutableListOf<TraceEvent>()

        /** [trace]'s migrations and the default-route call times, one per line, for an assertion message. */
        fun timeline(): String =
            "default-route migrate() began at $migrateTimes; MIGRATION records:" +
                trace.filterIsInstance<TraceEvent.Migration>().joinToString("") {
                    "\n  t=${it.at.inWholeMilliseconds}ms ${it.trigger} attempt=${it.attempt} ${it.outcome}"
                }

        /** Set by a test to make the next `migrate` calls park; complete it to let them return. */
        var gate: CompletableDeferred<Unit>? = null

        /** How many `migrate` calls have returned. `migrateCount - completed` is the in-flight count. */
        var completedCount: Int = 0
            private set

        override suspend fun migrate(target: MigrationTarget): MigrationResult {
            migrateArgs += target
            migrateTimes += now()
            delay(validation)
            gate?.await()
            completedCount++
            return result
        }

        fun stop() = job.cancel()

        // --- Unused by the reactor; present only to satisfy the interface. ---
        override val bufferFactory: BufferFactory get() = BufferFactory.Default
        override val capabilities: QuicCapabilities get() = QuicCapabilities.None
        override val state: StateFlow<QuicConnectionState> = MutableStateFlow(QuicConnectionState.Idle)
        override val unreadAtClose: StateFlow<QuicUnreadAtClose> = MutableStateFlow(QuicUnreadAtClose.ConnectionOpen)

        override suspend fun openStream(): QuicByteStream = error("unused")

        override suspend fun acceptStream(): QuicByteStream = error("unused")

        override fun streams(): Flow<QuicByteStream> = throw UnsupportedOperationException("unused")

        override suspend fun close(error: QuicError) = Unit
    }

    private fun options(
        monitor: NetworkMonitor,
        policy: MigrationPolicy = MigrationPolicy.Automatic,
        // Both left at their QuicOptions defaults on purpose: the budget tests below are about what
        // the library actually ships, so they must not restate it.
        idleTimeout: Duration = QuicOptions(alpnProtocols = listOf("test")).idleTimeout,
        cidLimit: Long = QuicOptions(alpnProtocols = listOf("test")).activeConnectionIdLimit,
    ) = QuicOptions(
        alpnProtocols = listOf("test"),
        migration = policy,
        networkMonitor = NetworkMonitorSource.Supplied(monitor),
        idleTimeout = idleTimeout,
        activeConnectionIdLimit = cidLimit,
    )

    /**
     * The driver's #574 data-plane signal, scriptable. A real [QuicheDriver] derives this from the
     * active path's `quiche_path_stats`; here a test sets it directly, which is what makes "the path
     * died and the platform said nothing" expressible with no backend at all — the same shape as
     * [SimNetworkMonitor] on the other trigger.
     */
    private fun livenessFlow() = MutableStateFlow<PathLiveness>(PathLiveness.Answering)

    private fun runReactor(
        monitor: NetworkMonitor,
        policy: MigrationPolicy = MigrationPolicy.Automatic,
        migrateResult: MigrationResult = MigrationResult.Succeeded(QuicLocalEndpoint("127.0.0.1", 51234)),
        pathLiveness: MutableStateFlow<PathLiveness> = livenessFlow(),
        standby: StandbyPaths = StandbyPaths.None,
        validation: Duration = Duration.ZERO,
        // Receiver, not just a parameter, so a test can advance the virtual clock. Every assertion in
        // this file used to be driven by a fresh `setNetworkId`, which is exactly the blind spot #453
        // lived in: the one thing no test could express was *time passing with no further input*.
        body: TestScope.(RecordingQuicConnection) -> Unit,
    ) = runTest {
        val connection =
            RecordingQuicConnection(
                UnconfinedTestDispatcher(testScheduler),
                migrateResult,
                { testScheduler.currentTime.milliseconds },
                validation,
            )
        val capture = TraceCapture.On(QuicTraceRecorder({ event -> connection.trace += event }, SimClock(testScheduler)))
        try {
            wireAutoMigration(options(monitor, policy), connection, monitor, pathLiveness, capture, standby)
            body(connection)
        } finally {
            connection.stop()
        }
    }

    /**
     * **Every leaf that claims to be retryable is actually retried — with no further network event.**
     *
     * [retryableWithoutNewInformation] is exhaustive at *compile* time: a new
     * [MigrationResult.Unmoved.Failed] leaf must state its own answer or the `when` fails to build. But
     * exhaustive is not the same as *tested*, and until this test only `PathNotValidated` was ever
     * driven through the retry path. The rest were covered by `failedResultKeepsObserving`, which
     * drives recovery with a second `setNetworkId` — the exact blind spot #453 lived in, because a
     * fresh link change short-circuits the wait and proves nothing about the backoff.
     *
     * So this walks the whole family against the field condition: one handoff, then **nothing**. Each
     * retryable leaf must produce a second attempt on time alone, and
     * [MigrationResult.Unmoved.Failed.EndpointNotSelectable] — the one leaf that answers `false`,
     * because this reactor only ever asks for [MigrationTarget.FreshLocalEndpoint] and repeating an
     * identical unserviceable request cannot change the answer — must not.
     *
     * `NoSpareConnectionId` is the case worth naming: it is #448, the peer's first NEW_CONNECTION_ID
     * still being in flight at connection start. Its fix is this retry, and until now nothing asserted
     * that the retry actually reaches it.
     */
    @Test
    @Suppress("DEPRECATION") // HandshakeNotConfirmed: never returned, still a leaf.
    fun everyRetryableLeafIsRetriedWithNoFurtherNetworkEvent() {
        val retryable: List<MigrationResult.Unmoved.Failed> =
            listOf(
                MigrationResult.Unmoved.Failed.HandshakeNotConfirmed,
                MigrationResult.Unmoved.Failed.AlreadyInProgress,
                MigrationResult.Unmoved.Failed.NoSpareConnectionId,
                MigrationResult.Unmoved.Failed.PathNotValidated,
                MigrationResult.Unmoved.Failed.LocalPathUnavailable(IllegalStateException("no route")),
                MigrationResult.Unmoved.Failed.ProbeRejected(-7),
                MigrationResult.Unmoved.Failed.SwitchRejected(-3),
            )
        for (leaf in retryable) {
            val monitor = SimNetworkMonitor.on(wifi)
            runReactor(monitor, migrateResult = leaf) { conn ->
                monitor.setNetworkId(cellular)
                assertEquals(1, conn.migrateCount, "$leaf: the handoff itself must attempt a migration")
                // The field condition: the device has finished handing off and is standing still, so
                // there is no further link change — only time.
                advanceTimeBy(idleTimeoutInTheField)
                assertTrue(
                    conn.migrateCount > 1,
                    "$leaf says it is retryable without new information, but after " +
                        "$idleTimeoutInTheField with no further network event the reactor made " +
                        "${conn.migrateCount} attempt(s). The leaf and the loop disagree, so the " +
                        "exhaustive `when` is documenting an intention the reactor does not carry out",
                )
            }
        }

        val monitor = SimNetworkMonitor.on(wifi)
        runReactor(monitor, migrateResult = MigrationResult.Unmoved.Failed.EndpointNotSelectable) { conn ->
            monitor.setNetworkId(cellular)
            advanceTimeBy(idleTimeoutInTheField)
            assertEquals(
                1,
                conn.migrateCount,
                "EndpointNotSelectable answers `false` to retryableWithoutNewInformation because this " +
                    "reactor only ever asks for FreshLocalEndpoint, so an identical repeat cannot be " +
                    "answered differently. Retrying it burns the loop on a question already settled.",
            )
        }
    }

    /** A standby link a test attaches by hand. [moves] counts the migrations made onto it. */
    private class ScriptedStandby(
        private val result: MigrationResult = MigrationResult.Succeeded(QuicLocalEndpoint("192.0.2.7", 40001)),
        /** How long each move onto the standby link takes to validate. */
        private val validation: Duration = Duration.ZERO,
    ) : StandbyPaths {
        private val state = MutableStateFlow<StandbyPath>(StandbyPath.Unavailable)
        var moves = 0
            private set

        fun attach(id: NetworkId) {
            state.value =
                StandbyPath.Ready(id) {
                    moves++
                    delay(validation)
                    // A reactor that stopped backing off would spin here forever on the test's
                    // unconfined dispatcher; end it instead, so the count can say so.
                    if (moves > SPIN_GUARD) MigrationResult.Unmoved.Impossible.ConnectionClosed else result
                }
        }

        override val current: StandbyPath get() = state.value
        override val changes: Flow<StandbyPath> = state
    }

    /**
     * A path that stops answering while the platform still names its link moves onto an attached
     * standby link, not onto the default route — which leads back onto the dead link.
     */
    @Test
    fun aSilentPathMovesOntoAnAttachedStandbyLink() {
        val monitor = SimNetworkMonitor.on(wifi)
        val liveness = livenessFlow()
        val standby = ScriptedStandby().apply { attach(cellular) }
        runReactor(monitor, pathLiveness = liveness, standby = standby) { conn ->
            liveness.value = PathLiveness.Silent
            assertEquals(1, standby.moves, "the attached standby link was not used")
            assertEquals(0, conn.migrateCount, "the default route leads back onto the dead link")
        }
    }

    /**
     * After a move onto the standby link, the platform naming that link as its default is no handoff:
     * the connection is already there.
     */
    @Test
    fun thePlatformNamingTheStandbyLinkAfterAMoveOntoItIsNoHandoff() {
        val monitor = SimNetworkMonitor.on(wifi)
        val liveness = livenessFlow()
        val standby = ScriptedStandby().apply { attach(cellular) }
        runReactor(monitor, pathLiveness = liveness, standby = standby) { conn ->
            liveness.value = PathLiveness.Silent
            liveness.value = PathLiveness.Answering
            monitor.setNetworkId(cellular)
            assertEquals(1, standby.moves)
            assertEquals(0, conn.migrateCount, "the connection was moved a second time onto the link it was already on")
        }
    }

    /** A control-plane handoff goes where the platform points, never to the standby link. */
    @Test
    fun aLinkChangeUsesTheDefaultRouteEvenWithAStandbyLinkAttached() {
        val monitor = SimNetworkMonitor.on(wifi)
        val standby = ScriptedStandby().apply { attach(cellular) }
        runReactor(monitor, standby = standby) { conn ->
            monitor.setNetworkId(ethernet)
            assertEquals(1, conn.migrateCount)
            assertEquals(0, standby.moves)
        }
    }

    /** Once on the standby link, that link going silent falls back to the default route. */
    @Test
    fun aSilentStandbyPathFallsBackToTheDefaultRoute() {
        val monitor = SimNetworkMonitor.on(wifi)
        val liveness = livenessFlow()
        val standby = ScriptedStandby().apply { attach(cellular) }
        runReactor(monitor, pathLiveness = liveness, standby = standby) { conn ->
            liveness.value = PathLiveness.Silent
            liveness.value = PathLiveness.Answering
            liveness.value = PathLiveness.Silent
            assertEquals(1, standby.moves)
            assertEquals(1, conn.migrateCount, "a dead standby path has nowhere to go but the default route")
        }
    }

    /**
     * A move back onto the default route lands on the link the platform names, so the standby link is
     * somewhere to go again when that path goes silent in turn.
     */
    @Test
    fun aMoveBackOntoTheDefaultRouteLeavesTheStandbyLinkToGoToAgain() {
        val monitor = SimNetworkMonitor.on(wifi)
        val liveness = livenessFlow()
        val standby = ScriptedStandby().apply { attach(cellular) }
        runReactor(monitor, pathLiveness = liveness, standby = standby) { conn ->
            liveness.value = PathLiveness.Silent // onto the standby link
            liveness.value = PathLiveness.Answering
            liveness.value = PathLiveness.Silent // back onto the default route, on wifi
            liveness.value = PathLiveness.Answering
            liveness.value = PathLiveness.Silent // wifi is dead: the standby link is the way out
            assertEquals(
                2,
                standby.moves,
                "the connection moved back onto wifi, but the reactor still believed it was on the standby " +
                    "link, so wifi dying sent it down the default route onto wifi again. " +
                    "standby moves=${standby.moves}, default-route moves=${conn.migrateCount}",
            )
            assertEquals(1, conn.migrateCount)
        }
    }

    /** The Wi-Fi address the monitor reports in the address-ownership tests. */
    private val wifiAddress = "192.0.2.10"

    /**
     * A standby move lands on the standby link its socket is pinned to, even when the monitor reports
     * the address it bound on no link, so the platform naming the standby link is no handoff.
     */
    @Test
    fun aStandbyMoveLandsOnTheStandbyLinkWhateverTheAddressesSay() {
        val monitor = SimNetworkMonitor.on(wifi)
        monitor.setLinkAddresses(mapOf(wifi to listOf(wifiAddress)))
        val liveness = livenessFlow()
        val standby = ScriptedStandby().apply { attach(cellular) }
        runReactor(monitor, pathLiveness = liveness, standby = standby) { conn ->
            liveness.value = PathLiveness.Silent
            liveness.value = PathLiveness.Answering
            monitor.setNetworkId(cellular)
            assertEquals(1, standby.moves)
            assertEquals(0, conn.migrateCount, "the connection was moved again onto the standby link it was pinned to")
        }
    }

    /**
     * A standby link that attaches while a data-plane retry is backing off is taken at once, not when
     * the backoff runs out.
     */
    @Test
    fun aStandbyLinkThatAttachesDuringABackoffIsTakenAtOnce() {
        val monitor = SimNetworkMonitor.on(wifi)
        val liveness = livenessFlow()
        val standby = ScriptedStandby()
        runReactor(
            monitor,
            migrateResult = MigrationResult.Unmoved.Failed.PathNotValidated,
            pathLiveness = liveness,
            standby = standby,
        ) { conn ->
            liveness.value = PathLiveness.Silent
            // Attempts at 0, 250ms and 750ms; the next is not due until 1750ms.
            advanceTimeBy(800.milliseconds)
            assertEquals(3, conn.migrateCount, "precondition: the dead-link ladder is backing off")

            standby.attach(cellular)
            assertEquals(1, standby.moves, "the standby link waited out a backoff it should have cut short")
            advanceTimeBy(observationWindow)
            // Three failures and the move: anything after it is the return schedule, not the ladder.
            assertEquals(
                4,
                conn.trace.filterIsInstance<TraceEvent.Migration>().count { it.trigger == TraceMigrationTrigger.PathStoppedAnswering },
                "the ladder kept probing the dead link after moving off it. ${conn.timeline()}",
            )
        }
    }

    /**
     * A standby link that fails keeps the backoff. It was already on offer to the attempt that failed,
     * so it is not news, and retrying onto it at once would spin on every immediate failure.
     */
    @Test
    fun aFailingStandbyLinkIsRetriedOnTheBackoffNotInALoop() {
        val monitor = SimNetworkMonitor.on(wifi)
        val liveness = livenessFlow()
        val standby = ScriptedStandby(MigrationResult.Unmoved.Failed.NoSpareConnectionId).apply { attach(cellular) }
        runReactor(monitor, pathLiveness = liveness, standby = standby) { conn ->
            liveness.value = PathLiveness.Silent
            // Attempts at 0, 250ms and 750ms, all onto the standby link.
            advanceTimeBy(800.milliseconds)
            assertEquals(3, standby.moves, "the standby link must be retried on the backoff's cadence")
            assertEquals(0, conn.migrateCount)
        }
    }

    /**
     * **The 2026-09-26 Samsung walk: a move onto the standby link was never undone.** A 4.6s Wi-Fi blip
     * moved the connection onto cellular; Wi-Fi answered again 0.4s later and stayed the platform's
     * healthy default, and Android reported nothing, so the connection stayed on roaming LTE for 62.7h.
     *
     * Here the default route answers from the start and the monitor is never touched after the blip:
     * the only way back is the reactor asking the default link on its own.
     */
    @Test
    fun aMoveOntoTheStandbyLinkIsUndoneOnceTheDefaultLinkAnswersWithNoPlatformEvent() {
        val monitor = SimNetworkMonitor.on(wifi)
        val liveness = livenessFlow()
        val standby = ScriptedStandby().apply { attach(cellular) }
        runReactor(monitor, pathLiveness = liveness, standby = standby, validation = ONE_RTT) { conn ->
            liveness.value = PathLiveness.Silent // the blip
            liveness.value = PathLiveness.Answering // the standby path carries the connection
            assertEquals(1, standby.moves, "precondition: the blip moved the connection onto the standby link")

            advanceTimeBy(returnBound)
            assertEquals(
                1,
                conn.migrateCount,
                "the default link answered throughout and the platform named it throughout, but the " +
                    "connection was still on the standby link $returnBound after the blip. ${conn.timeline()}",
            )
            advanceTimeBy(observationWindow * longRunWindows)
            assertEquals(1, standby.moves, "the connection flapped back onto the standby link. ${conn.timeline()}")
            assertEquals(1, conn.migrateCount, "the default link was probed again after the return. ${conn.timeline()}")
        }
    }

    /**
     * A default link that stays dark leaves the connection on the standby link, which is working, and
     * is asked again on a decaying schedule: soon at first, then about once a minute, never given up.
     */
    @Test
    fun aDefaultLinkThatStaysDarkIsAskedOnADecayingScheduleWithoutLeavingTheStandbyLink() {
        val monitor = SimNetworkMonitor.on(wifi)
        val liveness = livenessFlow()
        val standby = ScriptedStandby().apply { attach(cellular) }
        runReactor(
            monitor,
            migrateResult = MigrationResult.Unmoved.Failed.PathNotValidated,
            pathLiveness = liveness,
            standby = standby,
            validation = ABANDON_BUDGET,
        ) { conn ->
            liveness.value = PathLiveness.Silent
            liveness.value = PathLiveness.Answering
            val parkedAt = testScheduler.currentTime.milliseconds
            advanceTimeBy(observationWindow * 10)

            val starts = conn.migrateTimes.toList()
            assertTrue(starts.isNotEmpty(), "the default link was never asked again. ${conn.timeline()}")
            assertTrue(
                starts.first() - parkedAt <= returnBound,
                "the first return probe came ${starts.first() - parkedAt} after the move. ${conn.timeline()}",
            )
            val waits = starts.zipWithNext { a, b -> b - a - ABANDON_BUDGET }
            assertTrue(
                waits.zipWithNext().all { (a, b) -> b >= a },
                "the waits between return probes must never shrink: $waits. ${conn.timeline()}",
            )
            assertTrue(
                waits.last() >= observationWindow / 2,
                "the schedule never decayed: waits $waits. ${conn.timeline()}",
            )
            assertTrue(
                waits.last() <= observationWindow,
                "the schedule gave up or stretched past a minute: waits $waits. ${conn.timeline()}",
            )
            assertEquals(1, standby.moves, "the connection left the working standby link. ${conn.timeline()}")
        }
    }

    /** A change the platform reports restarts the return schedule: a link that changed is worth asking about now. */
    @Test
    fun aPlatformChangeWhileOnTheStandbyLinkRestartsTheReturnSchedule() {
        val monitor = SimNetworkMonitor.on(wifi)
        monitor.setLinkAddresses(mapOf(wifi to listOf(wifiAddress)))
        val liveness = livenessFlow()
        val standby = ScriptedStandby().apply { attach(cellular) }
        runReactor(
            monitor,
            migrateResult = MigrationResult.Unmoved.Failed.PathNotValidated,
            pathLiveness = liveness,
            standby = standby,
            validation = ABANDON_BUDGET,
        ) { conn ->
            liveness.value = PathLiveness.Silent
            liveness.value = PathLiveness.Answering
            advanceTimeBy(observationWindow * 10)
            val before = conn.migrateTimes.toList()
            assertTrue(before.size >= 2, "precondition: the schedule has decayed. ${conn.timeline()}")
            val decayedWait = before.last() - before[before.size - 2] - ABANDON_BUDGET
            // Clear of the probe in flight, so the change lands on a waiting schedule.
            advanceTimeBy(ABANDON_BUDGET + ONE_RTT)
            val changedAt = testScheduler.currentTime.milliseconds
            monitor.setLinkAddresses(mapOf(wifi to listOf(wifiAddress, "2001:db8:1::10")))
            advanceTimeBy(returnBound)
            val next = conn.migrateTimes.firstOrNull { it >= changedAt }
            assertTrue(
                next != null && next - changedAt <= returnBound && next - changedAt < decayedWait,
                "the platform reported a change at $changedAt, and the next return probe was still on the " +
                    "decayed $decayedWait-wait schedule. ${conn.timeline()}",
            )
        }
    }

    /**
     * A return the default link cannot hold is a flap, and the next return waits longer; a return that
     * holds lets the schedule start from the beginning the next time.
     */
    @Test
    fun aReturnTheDefaultLinkCannotHoldWaitsLongerBeforeTheNext() {
        val monitor = SimNetworkMonitor.on(wifi)
        val liveness = livenessFlow()
        val standby = ScriptedStandby().apply { attach(cellular) }
        runReactor(monitor, pathLiveness = liveness, standby = standby, validation = ONE_RTT) { conn ->
            fun parkOnStandby(): Duration {
                liveness.value = PathLiveness.Silent
                liveness.value = PathLiveness.Answering
                return testScheduler.currentTime.milliseconds
            }

            /** How long after [parkedAt] the return that follows it began. */
            fun returnedAfter(parkedAt: Duration): Duration {
                val returns = conn.migrateCount
                advanceTimeBy(returnBound)
                assertEquals(returns + 1, conn.migrateCount, "no return from the standby link. ${conn.timeline()}")
                return conn.migrateTimes.last() - parkedAt
            }

            val first = returnedAfter(parkOnStandby())
            // The default link goes silent again right after the return: a flap.
            val afterFlap = returnedAfter(parkOnStandby())
            assertTrue(
                afterFlap > first,
                "the return after a flap came $afterFlap after the move, no later than the first ($first): " +
                    "a link that cannot hold the connection is flapped onto at full rate. ${conn.timeline()}",
            )
            advanceTimeBy(observationWindow * longRunWindows)
            val afterAHeldReturn = returnedAfter(parkOnStandby())
            assertEquals(
                first,
                afterAHeldReturn,
                "a return that held must let the next one start from the beginning. ${conn.timeline()}",
            )
            assertEquals(3, standby.moves)
        }
    }

    /**
     * A move onto the standby link still in flight when a return's hold-down ends starts a schedule of
     * its own, and the hold-down's end, queued behind that move, does not cancel it.
     */
    @Test
    fun aMoveOntoTheStandbyLinkAsAHoldDownEndsIsStillReturnedFrom() {
        val monitor = SimNetworkMonitor.on(wifi)
        val liveness = livenessFlow()
        val standby = ScriptedStandby(validation = ONE_RTT).apply { attach(cellular) }
        runReactor(monitor, pathLiveness = liveness, standby = standby, validation = ONE_RTT) { conn ->
            liveness.value = PathLiveness.Silent
            liveness.value = PathLiveness.Answering
            advanceTimeBy(returnBound)
            assertEquals(1, conn.migrateCount, "precondition: the first return. ${conn.timeline()}")
            val returnedAt = conn.migrateTimes.last() + ONE_RTT

            // The default link goes silent just before the hold-down ends; the move onto the standby
            // link is still validating when it does.
            advanceTimeBy(returnedAt + RETURN_HOLD_DOWN - ONE_RTT / 2 - testScheduler.currentTime.milliseconds)
            liveness.value = PathLiveness.Silent
            liveness.value = PathLiveness.Answering
            advanceTimeBy(returnBound)
            assertEquals(2, standby.moves, "precondition: the second move onto the standby link. ${conn.timeline()}")
            assertEquals(
                2,
                conn.migrateCount,
                "the connection moved onto the standby link as the hold-down ended and never asked its way " +
                    "back: the hold-down's own end, queued behind the move, cancelled the new schedule. ${conn.timeline()}",
            )
        }
    }
}
