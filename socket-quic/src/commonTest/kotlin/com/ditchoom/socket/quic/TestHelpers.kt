package com.ditchoom.socket.quic

import com.ditchoom.socket.testkit.flight.recordedTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A QUIC test body on `Dispatchers.Default` with real time, bounded by [timeout] scaled by [testTimeScale]. It runs
 * inside [recordedTest], so a failure writes the flight recording of every connection the test touched and names the
 * files.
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
        withContext(Dispatchers.Default) {
            withTimeout(deadline) { block() }
        }
    }
}

/**
 * Raw value of the `QUIC_TEST_TIME_SCALE` env var (or null if unset/unreadable on
 * this target). Platform actual: `System.getenv` on JVM, `getenv` on K/N, `process.env`
 * on Node; WasmJs has no env access and returns null.
 */
internal expect fun timeScaleEnv(): String?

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
 */
internal fun testTimeScale(): Double = timeScaleEnv()?.trim()?.toDoubleOrNull()?.coerceIn(1.0, 10.0) ?: 1.0

/**
 * Scale a deadline/backstop [Duration] by [testTimeScale]. Apply to `withTimeout` budgets,
 * `runQuicTest` caps, and idle timeouts — anywhere a slower runner should simply be given more
 * wall-clock. Because the factor is uniform and `>= 1.0`, applying it to *every* duration in a
 * suite preserves the suite's timing relationships while granting absolute headroom on CI.
 */
internal val Duration.scaled: Duration get() = this * testTimeScale()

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
 * configuration (verifyPeer = true against the pinned harness CA) instead of the
 * verifyPeer = false the other targets use.
 */
internal expect fun isAppleKNative(): Boolean
