@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp.harness

import com.ditchoom.address.Dial
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.Deadline
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.connect
import com.ditchoom.tcp.runTestNoTimeSkipping
import com.ditchoom.tcp.tcpAvailable
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.readBuffer
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The `read(deadline)` contract conformance matrix from `RFC_READ_TIMEOUT_CONTRACT.md` §6.
 *
 * These five assertions encode the **proposed contract** (§3), not today's behavior. They run
 * unchanged on every platform against the in-process [SilentPeer] (accept-then-silence) fixture,
 * so a failure is a *provable* per-platform divergence. Current expected colors against each
 * platform's **default** implementation (**Phases 2 + 4a + 4b landed** — all platforms conformant):
 *
 * | Assertion (contract §3)                              | Axis | JVM                | Node | Apple | Linux |
 * |------------------------------------------------------|------|--------------------|------|-------|-------|
 * | [boundedReadOfSilentPeerTimesOut]                    | 1    | green              | green| green | green |
 * | [connectionSurvivesReadTimeoutForReading]            | 2    | green ✅ (was destructive) | green| green ✅ (was destructive) | green |
 * | [untilClosedReadOfSilentPeerDoesNotTimeOut]          | opt-out | green           | green| green | green |
 * | [connectionSurvivesReadTimeoutForWriting]            | 2    | green              | green| green | green |
 *
 * **Phase 4b** made Apple non-destructive
 * (`NWSocketWrapper.readRaw` captures the outstanding native receive in a `CompletableDeferred`,
 * `closeInternal` only on real EOF/error/close — macOS-CI-validated). With 4b the whole matrix is
 * green. **Do not "fix" a regression here by weakening the assertion.** Linux is the reference impl
 * (§3.1).
 */
class ReadTimeoutContractTests {
    private val deadline = 1.seconds

    /** Watchdog for a bounded read: well above [deadline] so an enforcing platform fires first. */
    private val watchdog = 6.seconds

    private fun boundedConfig() =
        TransportConfig.Default
            .leaked()
            .withReadPolicy(Deadline.Within(deadline))
            .withConnectTimeout(5.seconds)

    /**
     * Axis 1 (enforcement): a `Bounded(d)` read of a peer that sends nothing terminates by throwing
     * within `~d`, rather than blocking indefinitely.
     */
    @Test
    fun boundedReadOfSilentPeerTimesOut() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val peer = SilentPeer.start()
            val client =
                TcpConnection.connect(Dial("localhost", peer.port), ClientTls.Plaintext, config = boundedConfig()).orReturn {
                    error("no connection: $it")
                }
            try {
                val outcome = client.readOutcome(deadline, watchdog)
                assertTrue(
                    outcome is ReadOutcome.Threw,
                    "Bounded($deadline) read of a silent peer did not time out — deadline not enforced " +
                        "(RFC Axis 1). Outcome: $outcome",
                )
                assertTrue(
                    outcome.elapsed < deadline + 3.seconds,
                    "read timed out but far past the deadline (${outcome.elapsed} vs $deadline)",
                )
            } finally {
                client.abort()
                peer.close()
            }
        }

    /**
     * Axis 2 (non-destructive, read half): after a read times out, the connection stays open and a
     * subsequent read observes data the peer finally sends. A timeout is not a close.
     */
    @Test
    fun connectionSurvivesReadTimeoutForReading() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val peer = SilentPeer.start()
            val client =
                TcpConnection.connect(Dial("localhost", peer.port), ClientTls.Plaintext, config = boundedConfig()).orReturn {
                    error("no connection: $it")
                }
            try {
                // First read times out (peer is silent).
                val first = client.readOutcome(deadline, watchdog)
                assertTrue(first is ReadOutcome.Threw, "precondition: first read should time out; got $first")

                // Peer breaks its silence; a live connection must let us read it.
                val payload = "resurrected-after-timeout"
                peer.send(payload)
                val second =
                    withTimeoutOrNull(watchdog) {
                        runCatching { client.readBuffer(5.seconds) }
                    }
                assertNotNull(second, "second read after a read-timeout hung — connection unusable (RFC Axis 2)")
                val buffer =
                    second.getOrElse {
                        fail(
                            "second read after a read-timeout threw ${it::class.simpleName} — the timeout was " +
                                "destructive (RFC Axis 2). Error: $it",
                        )
                    }
                val received = buffer.readText(buffer.remaining())
                assertEquals(payload, received, "second read returned unexpected data")
            } finally {
                client.abort()
                peer.close()
            }
        }

    /**
     * Enforcement opt-out: an `UntilClosed` (infinite-deadline) read of a silent peer does **not**
     * time out — it stays parked (observed here as [ReadOutcome.WatchdogExpired]) rather than
     * throwing a [SocketTimeoutException] on some inherited default.
     */
    @Test
    fun untilClosedReadOfSilentPeerDoesNotTimeOut() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val peer = SilentPeer.start()
            val client =
                TcpConnection
                    .connect(
                        Dial("localhost", peer.port),
                        ClientTls.Plaintext,
                        config =
                            TransportConfig.Default
                                .leaked()
                                .withReadPolicy(Deadline.UntilClosed)
                                .withConnectTimeout(5.seconds),
                    ).orReturn {
                        error("no connection: $it")
                    }
            try {
                // Infinite deadline: over a bounded observation window it must remain parked.
                val observationWindow = 2.seconds
                val outcome = client.readOutcome(deadline = Duration.INFINITE, watchdog = observationWindow)
                assertTrue(
                    outcome is ReadOutcome.WatchdogExpired,
                    "UntilClosed read of a silent peer did not stay parked — the enforcement opt-out was " +
                        "not honored. Outcome: $outcome",
                )
            } finally {
                client.abort()
                peer.close()
            }
        }

    /**
     * A caller's own deadline that expires around a bounded read is the caller's cancellation, not the
     * read's timeout: the read must not convert it into a [SocketTimeoutException] (a caller that retries
     * on that would never see its cancellation), and the connection stays usable afterwards.
     */
    @Test
    fun enclosingDeadlineDuringBoundedReadIsTheCallersCancellation() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val peer = SilentPeer.start()
            val client =
                TcpConnection.connect(Dial("localhost", peer.port), ClientTls.Plaintext, config = boundedConfig()).orReturn {
                    error("no connection: $it")
                }
            try {
                val enclosing =
                    runCatching {
                        withTimeoutOrNull(deadline / 4) { client.readBuffer(watchdog) }
                    }
                assertTrue(
                    enclosing.isSuccess && enclosing.getOrNull() == null,
                    "the enclosing deadline expired during a $watchdog-bounded read and surfaced as " +
                        "${enclosing.exceptionOrNull() ?: enclosing.getOrNull()}, not as the caller's own timeout",
                )

                val payload = "after-enclosing-deadline"
                peer.send(payload)
                val buffer = client.readBuffer(watchdog)
                assertEquals(payload, buffer.readText(buffer.remaining()))
            } finally {
                client.abort()
                peer.close()
            }
        }

    /**
     * Axis 2 (non-destructive, write half): non-destructiveness extends to the write side — a write
     * issued after a read timed out succeeds on the still-open connection.
     */
    @Test
    fun connectionSurvivesReadTimeoutForWriting() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val peer = SilentPeer.start()
            val client =
                TcpConnection.connect(Dial("localhost", peer.port), ClientTls.Plaintext, config = boundedConfig()).orReturn {
                    error("no connection: $it")
                }
            try {
                val first = client.readOutcome(deadline, watchdog)
                assertTrue(first is ReadOutcome.Threw, "precondition: first read should time out; got $first")

                val wrote = withTimeoutOrNull(watchdog) { client.write("ping-after-timeout".toReadBuffer(), Deadline.Within(3.seconds)) }
                assertNotNull(wrote, "write after a read-timeout hung — connection unusable (RFC Axis 2)")
                wrote.fold({ }, { why -> fail("the read timeout was destructive to the write half (RFC Axis 2): the write answered $why") })
            } finally {
                client.abort()
                peer.close()
            }
        }
}
