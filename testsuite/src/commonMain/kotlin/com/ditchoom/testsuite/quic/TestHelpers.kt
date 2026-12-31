@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.testsuite.quic

import com.ditchoom.address.Dial
import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Value
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.quic.trySend
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.trace.TraceSink
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.testkit.testTimeScale as testkitTimeScale

/**
 * A QUIC test body on `Dispatchers.Default` with real time, bounded by [timeout] scaled by [testTimeScale]. It runs
 * inside [recordedTest], so a failure writes the flight recording of every connection the test touched and names the
 * files. A failure also carries the protocol timeline of the test's connections when the lane keeps trace rings.
 */
fun runQuicTest(
    timeout: Duration = 15.seconds,
    block: suspend CoroutineScope.() -> Unit,
): TestResult {
    // Scale the wall-clock deadline by [testTimeScale] so a loaded CI runner gets
    // proportionally more time without weakening any assertion logic (see scaled).
    val deadline = timeout.scaled
    // runTest's own budget must exceed the wall-clock [deadline] (plus margin for
    // setup/teardown) or it, not our withTimeout, fires first with a less useful
    // message. Tests that legitimately need more than the 15s default (e.g. the
    // passive-migration test, which does connect + echo + a NAT rebind + a
    // recovery round-trip) pass a larger [timeout]. The +15s margin is itself
    // scaled so teardown on a slow runner can't trip runTest before our backstop.
    return recordedTest(timeout = deadline + 15.seconds.scaled) {
        // Dumped just before the deadline cancels the wait, so a timeout names what it was stuck on.
        val stall = armStallDump(deadline - minOf(1.seconds, deadline / 10), "runQuicTest deadline $deadline is due")
        try {
            carryingItsTimeline {
                withContext(Dispatchers.Default) {
                    withTimeout(deadline) { block() }
                }
            }
        } finally {
            stall.disarm()
        }
    }
}

/** [body] as one test's: when it fails, the failure carries the timeline of the connections it opened. */
internal suspend fun carryingItsTimeline(body: suspend () -> Unit) {
    // The previous test's connections are not this test's timeline.
    TraceRings.beginTest()
    try {
        body()
    } catch (t: Throwable) {
        // A failure, a deadline or a cancel carries the protocol timeline of the connections this
        // test opened, as a SUPPRESSED exception: the type and message the test (or an
        // assertFailsWith around this call) sees are untouched, and Gradle's report prints it
        // under "Suppressed:" without anyone having captured stdout.
        TraceRings.report()?.let {
            t.addSuppressed(QuicProtocolTimeline(it))
            // Kotlin/Native's test report prints a failure's stack and message but NOT its suppressed
            // exceptions (measured on macosArm64), so there the timeline goes to the test's own output,
            // which Gradle keeps in the report's system-out.
            if (isKotlinNative()) println("QUIC-TIMELINE\n$it")
        }
        throw t
    }
}

/**
 * Multiplier applied to test **deadlines and backstops** — `runQuicTest`'s wall-clock
 * cap, per-op `withTimeout` budgets, and idle-timeout values. It lets a loaded CI runner
 * (set e.g. `QUIC_TEST_TIME_SCALE=3`) get proportionally more wall-clock without changing
 * any test's *logic*.
 *
 * Always `>= 1.0` (clamped to `[1.0, 10.0]`): tests only ever get *more* time, never less,
 * so up-scaling can never make an assertion vacuous or weaken a timing relationship — every
 * duration in a suite grows by the same factor, so ratios (e.g. "keepalive PING interval well
 * under the idle timeout", "idle fires before the read backstop") are preserved exactly. A
 * malformed/garbage value falls back to 1.0; an absurdly large one is capped so a typo can't
 * hang CI for hours.
 *
 * Public so platform test modules layered on this suite can scale their own native recv backstops
 * by the same factor.
 *
 * The implementation moved to :testkit so :http3 can reach it too — this module `api`s
 * :http3, so that module cannot depend back on this one. Kept here as a delegating alias so
 * the suite's existing call sites and their KDoc references keep working.
 */
fun testTimeScale(): Double = testkitTimeScale()

/**
 * Scale a deadline/backstop [Duration] by [testTimeScale]. Apply to `withTimeout` budgets,
 * `runQuicTest` caps, and idle timeouts — anywhere a slower runner should simply be given more
 * wall-clock. Because the factor is uniform and `>= 1.0`, applying it to *every* duration in a
 * suite preserves the suite's timing relationships while granting absolute headroom on CI.
 */
internal val Duration.scaled: Duration get() = this * testTimeScale()

/**
 * Run [block]; if it throws, print a one-line `DIFF-DEBUG` snapshot of the failing case ([label] +
 * [context]) to stdout, then rethrow unchanged. The soak/concurrency analogue of the H3 fuzz suites'
 * capture helper: a concurrency or soak failure (especially a load-induced timeout/hang surfacing as an
 * exception) self-reports the test's tuning — the active [testTimeScale] and the stream/connection counts
 * — so a CI flake is diagnosable from the log instead of just "timed out". `DIFF-DEBUG` is the shared grep
 * marker. [context] is evaluated only on failure; `inline` so the lambda may suspend.
 */
internal inline fun <T> withDiffDebug(
    label: String,
    context: () -> String,
    block: () -> T,
): T =
    try {
        block()
    } catch (t: Throwable) {
        println("DIFF-DEBUG $label ${context()}")
        throw t
    }

/** Internal marker thrown by [retryConnection] to abandon a drain-storm-wedged connection for a fresh one, saying [why]. */
private class RetryConnectionException(
    why: String,
) : Exception(why)

/**
 * Abandon the current connection inside a [withLiveQuicConnection] session and retry a FRESH one — call it
 * when a liveness probe (a warmup round-trip) shows the connection came up but won't pass bytes; [why] is what the probe saw.
 */
internal fun retryConnection(why: String): Nothing = throw RetryConnectionException(why)

/**
 * Establishes a QUIC connection that is PROVEN live, retrying a FRESH connection up to [attempts] times when
 * the connection comes up **wedged**: it handshakes, but then passes no bytes (streams open, but the
 * round-trip never completes), as after a transient `POSIXErrorCode 50: Network is down` flap on a
 * virtualized macOS runner's loopback. A fresh connection comes up healthy.
 *
 * The retry is scoped to the **establishment phase only**, so a real assertion never gets masked: the
 * [session] runs a warmup probe and calls `confirmLive()` once a round-trip succeeds. A wedge BEFORE
 * `confirmLive()` (the session calls [retryConnection], the probe hangs to the per-attempt [timeout], or the
 * handshake itself ran out of its bound) is retried; anything AFTER `confirmLive()` — a thrown
 * `AssertionError`, or a timeout once the connection was proven live — propagates unretried. Any other connect
 * failure fails the test with the connect's answer.
 *
 * @param timeout per-attempt budget: the handshake's bound, and the bound of the whole session; the enclosing
 *   [runQuicTest] budget must cover up to [attempts] of these.
 */
internal suspend fun withLiveQuicConnection(
    hostname: String,
    port: Int,
    quicOptions: QuicClientOptions,
    timeout: Duration,
    attempts: Int = 4,
    reason: String = "connection never came up live (drain-storm wedge)",
    session: suspend (connection: QuicConnection, confirmLive: () -> Unit) -> Unit,
) = withLiveAttempts(timeout, attempts, reason) { confirmLive ->
    connectQuic(Quiche, Dial(hostname, port), TEST_ALPN, quicOptions, within(timeout)) { session(this, confirmLive) }
}

/**
 * The attempt loop of [withLiveQuicConnection] for a connection [attempt] opens its own way (over a channel it holds, say):
 * [attempt] runs the session and answers its connect, calling `confirmLive` once the connection is proven live.
 */
internal suspend fun withLiveAttempts(
    timeout: Duration,
    attempts: Int = 4,
    reason: String,
    attempt: suspend (confirmLive: () -> Unit) -> com.ditchoom.outcome.Outcome<Unit, Failure>,
) {
    var lastWedge: Any = "no attempt made"
    repeat(attempts) {
        // A one-element array (not a captured var) so the flag the session sets is observable in the catch after
        // the exception unwinds the block.
        val confirmed = BooleanArray(1)
        try {
            val connected =
                withTimeout(timeout) { attempt { confirmed[0] = true } }
            val why = connected.fold({ return }, { it })
            when ((why as? NotOpened)?.why) {
                // The handshake's own bound ran out, or the connect's before it sent anything (a loaded host): the same
                // wedge, before any byte moved, retried the same.
                is TransportFailure.Timeout -> lastWedge = why
                else -> throw AssertionError("$reason: $why")
            }
        } catch (e: RetryConnectionException) {
            lastWedge = e // probe round-trip failed → drain-storm wedge, retry a fresh connection
        } catch (e: TimeoutCancellationException) {
            // A per-attempt timeout BEFORE liveness was confirmed is a wedge (the probe never round-tripped)
            // — retry. AFTER confirmLive() it's a genuine failure (e.g. keepalive broke) — propagate.
            if (confirmed[0]) throw e
            lastWedge = e
        }
    }
    throw AssertionError("$reason after $attempts attempts; the last: $lastWedge")
}

/**
 * Runs a client connection with QUIC trace capture enabled (RFC_DETERMINISTIC_SIMULATION.md §5 v1 grammar),
 * giving a real-network establishment a **diagnosable** failure. Two hardening levers:
 *
 *  - the handshake's bound [timeout] is [scaled] by [testTimeScale], so a loaded CI runner (with
 *    `QUIC_TEST_TIME_SCALE` set) gets proportionally more budget than the local default;
 *  - if the connect answers no connection, or [block] throws, the captured trace (DGRAM_OUT / DGRAM_IN + STATE
 *    lines) is folded into the thrown [AssertionError]'s **message**, so the packet-level trace lands durably in
 *    the CI job log.
 *
 * On success the trace is discarded — capture is zero-cost to the passing path. Deliberately does NOT retry
 * (contrast [withLiveQuicConnection]): a retry would mask the very failure whose trace we want to see.
 */
internal suspend fun withTracedQuicConnection(
    hostname: String,
    port: Int,
    quicOptions: QuicClientOptions,
    timeout: Duration,
    label: String,
    block: suspend (QuicConnection) -> Unit,
) {
    // UNLIMITED + trySend: the recorder emits from the connection's loop (non-suspend, off-thread), so a channel is
    // the simplest cross-platform thread-safe collector; drained only on the failure path.
    val traceLines = Channel<String>(Channel.UNLIMITED)
    val traced = quicOptions.withTrace(Tracing.Captured(QuicTraceCapture.sharing(TraceSink { traceLines.trySend(it.toString()) })))
    val failure: Throwable =
        try {
            connectQuic(Quiche, Dial(hostname, port), TEST_ALPN, traced, within(timeout.scaled)) { block(this) }
                .fold({ return }, { AssertionError("not connected: $it") })
        } catch (t: Throwable) {
            t
        }
    traceLines.close()
    val captured =
        buildList {
            while (true) {
                val line = traceLines.tryReceive().getOrNull() ?: break
                add(line)
            }
        }
    throw AssertionError(
        "$label: QUIC connection failed (scale=${testTimeScale()}, budget=${timeout.scaled}). " +
            "Captured ${captured.size} trace lines:\n" +
            captured.joinToString("\n").ifEmpty { "(no trace lines recorded before failure)" },
        failure,
    )
}

/**
 * Reactive replacement for `delay(N)` followed by an assertion: yields the dispatcher
 * until [predicate] holds, with [timeout] as a wall-clock backstop. Converges within
 * one scheduler tick once the awaited event fires — no fixed wait, no polling on
 * wall-clock time, no spinning the CPU.
 *
 * Use this anywhere a test was written like `delay(500) // let X propagate; assertEquals(…)`.
 * The [reason] is surfaced in the [TimeoutCancellationException] message when the
 * predicate never holds, making timeouts diagnose themselves.
 */
suspend fun awaitUntil(
    timeout: Duration,
    reason: String,
    predicate: () -> Boolean,
) {
    try {
        withTimeout(timeout) {
            while (!predicate()) yield()
        }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        throw AssertionError("awaitUntil($timeout) timed out: $reason")
    }
}

/**
 * True when the current runtime is a Kotlin/Native Apple target
 * (macosArm64, iosArm64, iosSimulatorArm64,
 * tvosArm64, tvosSimulatorArm64, watchosDeviceArm64,
 * watchosSimulatorArm64).
 *
 * Used by `QuicHarnessIntegrationTests` to select the Apple pinned-trust
 * configuration (certificateCheck = QuicCertificateCheck.Required.Default against the pinned harness CA) instead of the
 * certificateCheck = QuicCertificateCheck.Skipped the other targets use.
 */
expect fun isAppleKNative(): Boolean

/**
 * The text of the PEM file at [path], trimmed, or null when there is no such file (or it is not readable).
 *
 * The harness CA is read here, when a test runs, and not embedded in the generated `QuicHarnessConfig` source:
 * `gen-certs.sh` mints a new CA on every CI run, so an embedded PEM changed the compile inputs of every test
 * compilation of :quic on every run and none of them could come from Gradle's build cache.
 */
expect fun readHarnessCaCertPem(path: FilePath): String?

/**
 * `true` on every Kotlin/Native target (Apple and Linux), `false` on the JVM and Android.
 *
 * A platform fact, not a skip decision: a test that must not run on K/N because of a filed defect
 * names the issue itself, through `recordSkip` with [SkipReason.BlockedByIssue], next to the code
 * the issue is about. (Contrast [quicHarnessAvailability], which IS the decision, because the cause
 * there varies by simulator and environment variable.)
 */
expect fun isKotlinNative(): Boolean

/**
 * Whether the QUIC harness suite can run here.
 *
 * Two named outcomes rather than `SkipReason?`, because the nullable form made "it can run" an
 * *absence*: the docstring had to explain what `null` meant, and every call site re-derived the
 * decision as an `if (reason != null)` that reads as a null-check rather than as a choice. It is
 * also not a `Boolean` — the caller has to route the reason through `recordSkip`, and the `Boolean`
 * form let callers early-return, which on Kotlin/Native is reported as a **pass**: a suite that
 * stopped running and a genuinely passing suite were the same green tick.
 *
 * NOT a platform limitation — QUIC works fine on the iOS Simulator. The blocker is the
 * Kotlin/Native test runner: KGP launches simulator tests with `simctl spawn --standalone`, which
 * runs the test binary OUTSIDE the simulator's `launchd_sim` service context, so the network
 * daemons (nehelper / nw services) a connection needs are unreachable. Raw-socket TCP doesn't need
 * them, which is why the rest of the Apple suite passes and hides this.
 *
 * The fix is to run the iOS-simulator test task with `standalone = false` against a pre-booted
 * simulator: the root build does that, and sets `QUIC_SIM_BOOTED=1`, when the lane exports
 * `IOS_SIMULATOR_BOOTED_UDID` (build-apple.yaml's iOS shard). tvOS/watchOS still run standalone and
 * report this skip. macOS K/N (no simulator, real network stack) returns
 * [QuicHarnessAvailability.Available] and validates the QUIC client.
 */
expect fun quicHarnessAvailability(): QuicHarnessAvailability

/**
 * Whether a lane can stand up a QUIC connection to the harness at all — the decision
 * [quicHarnessAvailability] returns.
 *
 * Deliberately NOT a report on whether a connection attempt *succeeded*: that is the harness being
 * down or the test being wrong, and it belongs to the suite, not to this gate. Collapsing the two
 * is #577 — the shape where an assertion failure inside a test body reads as "harness unreachable"
 * and the lane goes green.
 */
sealed interface QuicHarnessAvailability {
    /** The network services a QUIC connection needs are reachable from this lane. */
    data object Available : QuicHarnessAvailability

    /**
     * This lane cannot open a QUIC connection to the harness, for [reason]. [gate] says whether a lane that must run every
     * test fails on it: the default does, as a lane that provisions the harness has no reason to skip.
     */
    @Value
    class Unavailable(
        val reason: SkipReason,
        val gate: SkipGate = SkipGate.LaneMustRunEveryTest,
    ) : QuicHarnessAvailability
}
