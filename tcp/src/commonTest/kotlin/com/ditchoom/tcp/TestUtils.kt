@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.foreignByteSegments
import com.ditchoom.io.ByteOut
import com.ditchoom.io.Deadline
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.harness.HarnessConfig
import com.ditchoom.testkit.scaled
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.asWriteException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.reflect.KClass
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Returns true if running in an iOS/tvOS/watchOS Simulator environment.
 * iOS Simulators in CI often have restricted network access to external hosts.
 */
expect fun isRunningInSimulator(): Boolean

/**
 * True on ART (a device or an emulator): the platform's own TLS engine, resolver and sockets, which the JDK's differ from in
 * places a test cannot make agree. See [skippedOnArt].
 */
internal expect fun isAndroidRuntime(): Boolean

/** The reason of every skip for a TLS peer that must answer after the client ended its direction. */
internal const val ART_NO_HALF_CLOSE = "ART's Conscrypt server cannot write after the client's close_notify"

/**
 * Records a named skip of [site] and answers true when this is ART, where [why] holds; false anywhere else. For a test
 * whose peer or whose evidence is the platform's own and cannot be made to behave as the JDK's does.
 */
internal fun skippedOnArt(
    site: kotlin.reflect.KClass<*>,
    why: String,
): Boolean {
    if (!isAndroidRuntime()) return false
    recordSkip(site, SkipReason.HostBehaviourDiffers("$why; the JVM and native lanes run this"), SkipGate.HostCannotProvideIt(why))
    return true
}

/**
 * Platform-specific return type for test functions.
 * On JVM/K/N: Unit (required by K/N test framework).
 * On JS: Any (allows returning Promise for mocha async test tracking).
 */
expect class TestRunResult

/**
 * Runs a test with real-time timeout (no virtual time skipping).
 * Platform-specific: uses runBlocking on JVM/Native, GlobalScope.promise on JS.
 */
internal expect fun runTestNoTimeSkipping(
    count: Int = 1,
    timeout: Duration = 30.seconds,
    block: suspend CoroutineScope.() -> Unit,
): TestRunResult

/**
 * Returns once the kernel holds [connections] completed handshakes for the listener on [port] that nothing has accepted. A
 * connect that returned is not that: the server side of the handshake finishes when its last ACK is processed, which a loaded
 * host can defer, so two clients that connected in order can queue in the other order. A test whose order is the queue's waits
 * here between the dials. Where the platform exposes no such count (JVM, Apple, Node) it returns at once.
 */
internal expect suspend fun awaitQueuedAtListener(
    port: Int,
    connections: Int,
)

/** What a test needs of the host that a platform's simulator or sandbox can lack, and that a probe can tell. */
internal enum class HostNeed(
    val capability: String,
) {
    /** A Node.js TLS server the test starts as a child process (`node` on the PATH of the test process). */
    NodeTlsServer("node on the test process's PATH"),

    /** Security.framework evaluating a certificate chain: a refusal asserted without it passes for the wrong reason. */
    TrustEvaluation("a trust daemon to evaluate certificate chains"),

    /** Sockets of its own: a browser opens none; Node, the JVM and every native target do. TCP tests return where it is missing. */
    Sockets("a process that opens sockets"),

    /**
     * A system that calls a peer's reset a reset also to calls it meets while a write runs. Windows does not always: of 500 resets in the middle
     * of writes, 6 were WSAECONNABORTED to the write and to the read after it (plain Java NIO on Windows 11, 2026-12-31), the word it has for
     * a connection it ended by itself. Nothing tells the two apart, so the library passes on what the system said.
     */
    ResetNamedDuringWrites("a system that names a peer's reset to a write it interrupts"),
}

/** A browser opens no sockets; Node, the JVM and every native target do. TCP tests return where this is false. */
fun tcpAvailable(): Boolean = hostLacks(HostNeed.Sockets) == null

/** Why this host cannot provide [need], or null when it can. Probed, not assumed from the platform's name. */
internal expect fun hostLacks(need: HostNeed): String?

/** [cannotRunHere] for a test that starts a Node TLS server and dials it with the certificate check off. */
internal fun cannotStartNodeTlsServerHere(site: KClass<*>): Boolean = cannotRunHere(site, HostNeed.NodeTlsServer)

/** [cannotRunHere] for a test that dials its Node TLS server with the certificate check on and asserts the chain's fate. */
internal fun cannotCheckTlsChainHere(site: KClass<*>): Boolean = cannotRunHere(site, HostNeed.NodeTlsServer, HostNeed.TrustEvaluation)

/**
 * True, after recording a loud skip for [site], when this host cannot provide one of [needs]: the caller returns without
 * running the body. False when every need is met, and the test goes on. Replaces the blanket `isRunningInSimulator()`
 * early return, which reported "passed" for a body it never ran and hid the cases a booted simulator can run.
 */
internal fun cannotRunHere(
    site: KClass<*>,
    vararg needs: HostNeed,
): Boolean {
    for (need in needs) {
        val why = hostLacks(need) ?: continue
        val reason =
            when (need) {
                HostNeed.NodeTlsServer, HostNeed.Sockets, HostNeed.ResetNamedDuringWrites -> SkipReason.TransportUnavailable(why)
                HostNeed.TrustEvaluation -> SkipReason.SimulatorLacksNetworkServices(why)
            }
        // A lane that promised a trust daemon (a booted simulator) must run these; no lane can give a simulator node.
        val gate = if (need == HostNeed.NodeTlsServer) SkipGate.HostCannotProvideIt(need.capability) else SkipGate.LaneMustRunEveryTest
        recordSkip(site, reason, gate)
        return true
    }
    return false
}

/**
 * Wait for a mutex to be unlocked with a timeout.
 * This prevents tests from hanging indefinitely if the unlock never happens.
 */
internal suspend fun Mutex.lockWithTimeout(
    timeout: Duration = 10.seconds,
    owner: Any? = null,
) {
    withTimeout(timeout) {
        lock(owner)
    }
}

/**
 * Await what a handler on another dispatcher completes, or fail naming [what] was being waited for.
 *
 * This is the synchronisation a `delay(N)`-then-assert test was missing (#381): the wait ends when
 * the handler says so, not after a constant that a loaded runner loses the race against, and the
 * evidence travels *through* the [Deferred] — a thread-safe handoff — so the test coroutine never
 * reads a plain `var` the handler wrote on `Dispatchers.Default`, which on Kotlin/Native is an
 * unsynchronised cross-thread read that need not observe the write at all.
 *
 * `T : Any` so that a `null` from [withTimeoutOrNull] can only mean the budget expired; and
 * [withTimeoutOrNull] rather than `withTimeout` + `catch`, because a caught
 * [TimeoutCancellationException] could just as well be an *enclosing* budget's (the
 * [runTestNoTimeSkipping] watchdog) and would then be reported as this wait's. The budget is
 * [scaled] so a slow lane widens it without touching the test.
 */
internal suspend fun <T : Any> Deferred<T>.awaitOrFail(
    what: String,
    timeout: Duration = 10.seconds.scaled,
): T = withTimeoutOrNull(timeout) { await() } ?: fail("timed out after $timeout waiting for $what")

/**
 * Gate for the IPv6 suites. `true` means run the body; otherwise a `[TEST-SKIPPED]` line has been
 * recorded and the caller returns.
 *
 * The bare `if (!supportsIPv6()) return` this replaces was invisible: on Kotlin/Native there is no
 * `assume`, so the report recorded the early return as a **pass**. [SkipGate.HostCannotProvideIt]
 * because no lane setting gives a host an IPv6 stack it does not have — the skip is counted by the
 * CI inventory but is never a failure.
 */
internal fun requireIPv6(site: KClass<*>): Boolean {
    if (supportsIPv6()) return true
    recordSkip(
        site,
        SkipReason.TransportUnavailable(
            "IPv6: supportsIPv6() is false here — the probe found no IPv6 address on " +
                "any interface (JVM: non-loopback; Node: loopback), or the target hard-codes it (wasmJs)",
        ),
        gate = SkipGate.HostCannotProvideIt("IPv6"),
    )
    return false
}

// ──────────────────────────────────────────────────────────────────────
// Harness reachability (see test-harness/ and TESTING_STRATEGY.md §3a)
// ──────────────────────────────────────────────────────────────────────

/**
 * Host the local test harness is reachable on for the current platform.
 *
 * JVM / K-Native / Apple: returns `HarnessConfig.host` (typically `127.0.0.1`)
 * — harness and test share the runner.
 *
 * Browser (JS/wasmJs): same default. Browser targets do not exercise the
 * socket harness today (no raw-socket surface), so this value is consumed
 * only by potential future WebSocket-shape tests; switch the browser actual
 * to `window.location.hostname` if that ever changes.
 */
internal expect fun harnessHost(): String

/**
 * `true` when the harness TCP echo endpoint is reachable from this process.
 *
 * Probes `HarnessConfig.echoPort` on [harnessHost] with a 500 ms budget.
 * Used by harness-backed tests so the suite stays green when the local
 * stack isn't up (e.g. local dev without Docker, or a CI runner where
 * `harnessUp` no-op'd because the host isn't supported).
 *
 * Returns `false` immediately on browser/wasmJs (`WEBSOCKETS_ONLY`).
 */
internal suspend fun isHarnessAvailable(): Boolean {
    if (!tcpAvailable()) return false
    return try {
        connectTcp(
            Dial(harnessHost(), HarnessConfig.echoPort),
            ClientTls.Plaintext,
            config = TransportConfig.Default.leaked().withConnectTimeout(500.milliseconds),
        ) {
            // immediate close — we just needed to know the listener is alive
        }.orReturn { error("no connection: $it") }
        true
    } catch (_: Throwable) {
        false
    }
}

/**
 * Gate for the harness-backed tests: `true` means run the body. A harness that answers nothing is a skip that says so
 * (a `[TEST-SKIPPED]` line naming [site] and the endpoint probed, counted by the inventory), never a silent early return that
 * reads as a pass: a test that did not run must not look like one that did. A host that has no Docker cannot provide the
 * harness, so this is no failure under `SOCKET_REQUIRE_ALL_TESTS=1` (as [requireNetemBlackhole]).
 */
internal suspend fun requireHarness(site: KClass<*>): Boolean {
    if (isHarnessAvailable()) return true
    recordSkip(
        site,
        SkipReason.HarnessUnreachableFromDevice(
            "docker harness echo at ${harnessHost()}:${HarnessConfig.echoPort} answered nothing from this process — stack not up on this host",
        ),
        gate = SkipGate.HostCannotProvideIt("docker test harness"),
    )
    return false
}

/**
 * What the harness `netem-blackhole` endpoint did with one SYN.
 *
 * Three outcomes, and none may be folded into another. The `isNetemAvailable(): Boolean` this
 * replaces mapped every throwable to `false`, so "the harness is down" and "the harness is up but
 * the blackhole is not blackholing" were the same silent early return — which is how the harness
 * ran for months with a `netem loss 100%` qdisc that also dropped ARP replies: no SYN ever left the
 * client host, Linux answered `connect()` with EHOSTUNREACH once the neighbour entry failed, and the
 * root tests either swallowed that as a `SocketException` or timed out inside the ~3 s ARP retry
 * window and passed for the wrong reason (PR #501).
 */
internal sealed interface BlackholeProbe {
    /** The SYN went out and nothing came back inside the budget: the egress drop is in place. */
    data object Blackholing : BlackholeProbe

    /** The listener answered — a SYN-ACK arrived, so the drop filter is not installed. */
    data object Answered : BlackholeProbe

    /** `connect()` failed outright (no route, refused, …): the endpoint is not reachable at L2/L3. */
    data class Unreachable(
        val cause: Failure,
    ) : BlackholeProbe
}

/**
 * Longer than Linux's ARP retry window (`mcast_solicit` × `retrans_time` ≈ 3 s), on purpose: a
 * budget shorter than that cannot tell "address resolution still pending" from "SYN-ACK dropped",
 * and would report [BlackholeProbe.Blackholing] for a blackhole that has stopped answering ARP.
 * Paid once per process — see [requireNetemBlackhole].
 */
private val BLACKHOLE_PROBE_BUDGET = 5.seconds

/**
 * Send one SYN to `HarnessConfig.netemBlackholeHost:netemBlackholePort` and classify what happened.
 * A deadline expiry answers [NotOpened] with [ConnectionFailureReason.Timeout] on every platform.
 */
internal suspend fun probeNetemBlackhole(): BlackholeProbe =
    connectTcp(
        Dial(HarnessConfig.netemBlackholeHost, HarnessConfig.netemBlackholePort),
        ClientTls.Plaintext,
        config = TransportConfig.Default.leaked().withConnectTimeout(BLACKHOLE_PROBE_BUDGET),
    ) { }
        .fold(
            { BlackholeProbe.Answered },
            { why ->
                // The SYN-ACK is dropped: the connect's own deadline passes.
                if (why is NotOpened.NoAnswer.Silent) {
                    BlackholeProbe.Blackholing
                } else {
                    BlackholeProbe.Unreachable(why)
                }
            },
        )

/** The probe runs once per test process; every netem-backed test in it reads the same verdict. */
private sealed interface BlackholeProbeState {
    data object Pending : BlackholeProbeState

    data class Done(
        val probe: BlackholeProbe,
    ) : BlackholeProbeState
}

private val blackholeProbeLock = Mutex()
private var blackholeProbeState: BlackholeProbeState = BlackholeProbeState.Pending

private suspend fun cachedBlackholeProbe(): BlackholeProbe =
    blackholeProbeLock.withLock {
        when (val state = blackholeProbeState) {
            is BlackholeProbeState.Done -> state.probe
            BlackholeProbeState.Pending -> probeNetemBlackhole().also { blackholeProbeState = BlackholeProbeState.Done(it) }
        }
    }

/**
 * Gate for the netem-backed tests. `true` means run the body. Otherwise the caller returns at once,
 * because this has already either recorded a loud skip or failed the test:
 *
 *  - **Harness absent** (the echo probe answers nothing, or this platform has no TCP at all) →
 *    `[TEST-SKIPPED]` with [SkipGate.HostCannotProvideIt]: a CI macOS runner has no Docker and no
 *    lane setting can give it one, so this must not go red under `SOCKET_REQUIRE_ALL_TESTS=1`.
 *  - **Harness up, blackhole answered the SYN** → `fail()`, everywhere: a completed handshake is a
 *    definite verdict that the egress drop filter is not installed.
 *  - **Harness up, blackhole unreachable** (EHOSTUNREACH, ECONNREFUSED, …) → `[TEST-SKIPPED]` with
 *    [SkipGate.LaneMustRunEveryTest], which is a **failure** on the lane that provisions the bridge
 *    route (Linux, `SOCKET_REQUIRE_ALL_TESTS=1`) and a loud, counted skip elsewhere. Not an
 *    unconditional failure because a developer Mac running Docker Desktop has the harness up and no
 *    route to the bridge subnet at all; whether its LAN gateway turns a private-range SYN into a
 *    timeout or an ICMP unreachable is not a property of this repository.
 */
internal suspend fun requireNetemBlackhole(site: KClass<*>): Boolean {
    val endpoint = "${HarnessConfig.netemBlackholeHost}:${HarnessConfig.netemBlackholePort}"
    if (!isHarnessAvailable()) {
        recordSkip(
            site,
            SkipReason.HarnessUnreachableFromDevice(
                "docker harness echo at ${harnessHost()}:${HarnessConfig.echoPort} answered nothing from this " +
                    "process, so the netem-blackhole at $endpoint was not probed — stack not up on this host",
            ),
            gate = SkipGate.HostCannotProvideIt("docker test harness"),
        )
        return false
    }
    return when (val probe = cachedBlackholeProbe()) {
        BlackholeProbe.Blackholing -> true
        BlackholeProbe.Answered ->
            fail(
                "harness is up but netem-blackhole $endpoint completed the TCP handshake — its egress " +
                    "drop filter is not installed (test-harness/docker-compose.yml, service netem-blackhole)",
            )
        is BlackholeProbe.Unreachable -> {
            recordSkip(
                site,
                SkipReason.HarnessUnreachableFromDevice(
                    "harness is up but netem-blackhole $endpoint failed outright within " +
                        "$BLACKHOLE_PROBE_BUDGET: ${probe.cause} — on a Linux host that is an ARP/route " +
                        "failure (the blackhole stopped answering ARP), not a blackhole",
                ),
                gate = SkipGate.LaneMustRunEveryTest,
            )
            false
        }
    }
}

/**
 * Writes all of [buffer] through the public verb, waiting at most [deadline], and answers how many bytes that was. A write that failed throws,
 * so no test goes on as if its peer had the bytes; a test about the failure itself reads the [write]'s own answer.
 */
internal suspend fun ByteOut.writeOrThrow(
    buffer: ReadBuffer,
    deadline: Duration = Duration.INFINITE,
): Int {
    val count = buffer.remaining()
    write(buffer, deadline.asPolicy()).fold({ }, { why -> throw why.asWriteException(deadline) })
    return count
}

/** [writeOrThrow] for several buffers as one message, sent in one gather where the connection can make one. */
@OptIn(InternalBufferApi::class)
internal suspend fun ByteOut.writeTogetherOrThrow(
    buffers: List<ReadBuffer>,
    deadline: Duration = Duration.INFINITE,
): Int {
    val count = buffers.sumOf { it.remaining() }
    write(foreignByteSegments(buffers) { }, deadline.asPolicy()).fold({ }, { why -> throw why.asWriteException(deadline) })
    return count
}

private fun Duration.asPolicy(): Deadline = if (isInfinite()) Deadline.UntilClosed else Deadline.Within(this)
