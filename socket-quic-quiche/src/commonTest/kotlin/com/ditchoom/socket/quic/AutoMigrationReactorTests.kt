@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.ditchoom.socket.quic

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.socket.NetworkMonitor
import com.ditchoom.socket.quic.sim.SimClock
import com.ditchoom.socket.quic.sim.SimNetworkMonitor
import com.ditchoom.socket.quic.trace.QuicTraceRecorder
import com.ditchoom.socket.quic.trace.TraceCapture
import com.ditchoom.socket.testkit.flight.recordedTest
import com.ditchoom.socket.testkit.trace.TraceEvent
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
    ) = recordedTest {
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

    /** The Wi-Fi address the monitor reports in the address-ownership tests. */
    private val wifiAddress = "192.0.2.10"
}
