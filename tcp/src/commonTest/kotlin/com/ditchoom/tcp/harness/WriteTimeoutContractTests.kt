@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp.harness

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.TcpConnection
import com.ditchoom.tcp.TcpConnectionLife
import com.ditchoom.tcp.TcpOptions
import com.ditchoom.tcp.connect
import com.ditchoom.tcp.runTestNoTimeSkipping
import com.ditchoom.tcp.tcpAvailable
import com.ditchoom.tcp.writeOrThrow
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.isClosedFailure
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The `write(deadline)` contract conformance matrix from `RFC_WRITE_TIMEOUT_CONTRACT.md`.
 *
 * The write contract is deliberately **asymmetric** to the read contract (`RFC_READ_TIMEOUT_CONTRACT.md`),
 * because a stalled write is *back-pressure* (connection-global TCP flow control), not the per-stream
 * "no data yet" of a stalled read:
 *
 *  1. **Default = suspend / back-pressure.** The shipped default [Deadline.UntilClosed] (infinite
 *     deadline) makes a write to a peer that never drains *suspend*, not fail — a blocked writer is
 *     normal flow control, and killing a usable connection over transient back-pressure is wrong.
 *  2. **`Bounded(d)` is enforced.** A caller that opts into a write deadline gets it: the write throws
 *     within `~d` rather than suspending forever.
 *  3. **`Bounded(d)` timeout is uniform** [SocketTimeoutException] (never a bare kotlinx
 *     `TimeoutCancellationException`, an errno string, or a hang).
 *  4. **`Bounded(d)` timeout is DESTRUCTIVE (auto-close).** Opposite of the read contract: when a
 *     *bounded* write blows its deadline the send buffer is wedged and the connection's write capacity
 *     is gone, so the connection is closed. This is the one place a write-timeout kills the connection,
 *     and it is opt-in — the default never does.
 *
 * These assertions run unchanged on every platform against the in-process [NonDrainingPeer]
 * (accept-then-never-read) fixture, so a failure is a *provable* per-platform divergence. The JVM
 * *blocking* and *selector* variants are exercised separately in `JvmWriteTimeoutVariantTests`
 * (commonJvmTest) — that is where the blocking path's Axis-2 hang (deadline dropped) is provable, since
 * blocking is never the default.
 */
class WriteTimeoutContractTests {
    private val deadline = 1.seconds

    /** Watchdog for a bounded write: well above [deadline] so an enforcing platform fires first. */
    private val watchdog = 6.seconds

    /** Observation window for the suspend (infinite-deadline) case: short — we assert it stays parked. */
    private val suspendObservation = 3.seconds

    private fun clientOptions() = TcpOptions.Default.withSendBuffer(NonDrainingPeer.SMALL_SOCKET_BUFFER.bytes)

    private fun boundedConfig() =
        TcpConfig.client(
            TransportConfig.Default
                .leaked()
                .withWritePolicy(Deadline.Within(deadline))
                .withConnectTimeout(5.seconds),
            options = clientOptions(),
        )

    private fun suspendConfig() =
        TcpConfig.client(
            TransportConfig.Default
                .leaked()
                .withWritePolicy(Deadline.UntilClosed)
                .withConnectTimeout(5.seconds),
            options = clientOptions(),
        )

    /**
     * Contract §1 (default back-pressures by suspending): an [Deadline.UntilClosed] (infinite
     * deadline) write to a peer that never drains **suspends** — observed as [WriteOutcome.WatchdogExpired]
     * — rather than throwing. A blocked writer is flow control, not an error, and the connection is not
     * killed. (A path that instead acknowledges never-read bytes yields [WriteOutcome.CompletedWithoutBackpressure].)
     */
    @Test
    fun untilClosedWriteToNonDrainingPeerSuspends() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val peer = NonDrainingPeer.start()
            val client = TcpConnection.connect(Dial("localhost", peer.port), suspendConfig()).orReturn { error("no connection: $it") }
            try {
                peer.awaitAccepted()
                val outcome = client.writeOutcome(deadline = kotlin.time.Duration.INFINITE, watchdog = suspendObservation)
                assertTrue(
                    outcome is WriteOutcome.WatchdogExpired,
                    "UntilClosed write to a non-draining peer did not suspend on back-pressure — it should " +
                        "park, not fail (RFC write §1). Outcome: $outcome",
                )
            } finally {
                client.abort()
                peer.close()
            }
        }

    /**
     * Contract §2 (enforcement): a `Bounded(d)` write to a peer that never drains terminates by throwing
     * within `~d`, rather than back-pressuring indefinitely.
     */
    @Test
    fun boundedWriteToNonDrainingPeerTimesOut() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val peer = NonDrainingPeer.start()
            val client = TcpConnection.connect(Dial("localhost", peer.port), boundedConfig()).orReturn { error("no connection: $it") }
            try {
                peer.awaitAccepted()
                val outcome = client.writeOutcome(deadline, watchdog)
                assertTrue(
                    outcome is WriteOutcome.Threw,
                    "Bounded($deadline) write to a non-draining peer did not time out — deadline not enforced " +
                        "(RFC write §2). Outcome: $outcome",
                )
                assertTrue(
                    outcome.elapsed < deadline + 3.seconds,
                    "write timed out but far past the deadline (${outcome.elapsed} vs $deadline)",
                )
            } finally {
                client.abort()
                peer.close()
            }
        }

    /**
     * Contract §3 (uniform type): the bounded-write timeout throws [SocketTimeoutException], never a bare
     * kotlinx `TimeoutCancellationException` (Apple/Node), an errno-string exception, nor an
     * `IllegalState`/hang.
     */
    @Test
    fun boundedWriteTimeoutThrowsSocketTimeoutException() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val peer = NonDrainingPeer.start()
            val client = TcpConnection.connect(Dial("localhost", peer.port), boundedConfig()).orReturn { error("no connection: $it") }
            try {
                peer.awaitAccepted()
                val outcome = client.writeOutcome(deadline, watchdog)
                assertTrue(
                    outcome is WriteOutcome.Threw,
                    "write did not throw on timeout; outcome: $outcome",
                )
                assertTrue(
                    (outcome.error is TransportException && outcome.error.failure is TransportFailure.Timeout),
                    "write-timeout surfaced as ${outcome.error::class.simpleName}, not SocketTimeoutException " +
                        "(RFC write §3). Error: ${outcome.error}",
                )
            } finally {
                client.abort()
                peer.close()
            }
        }

    /**
     * Contract §4 (destructive — the deliberate asymmetry with reads): after a `Bounded` write times out
     * with part of it sent, the connection is **closed**. `isOpen` is false and a subsequent write fails with
     * [SocketClosedException] — the timeout wedged the send buffer and killed the write half, so the
     * connection is not handed back as usable (unlike a read timeout, which is non-destructive).
     *
     * The rule is by what of the write that threw had left (`WriteWithin.kt`): a bound that passes before any byte of it left lets the link go
     * on, since the peer has no part of a message. The writes here are 256 KiB into two 8 KiB buffers, so the one that blocks has as a rule had a
     * part taken. Not always: on Windows the last bytes of the first piece left in the moment its bound passed, which filled the buffer to the
     * byte, and the next piece was refused whole. So the failure's own count says which half of the rule is held here. Each half is held by
     * construction in `WriteWithinTests` (a link that takes none, a link that takes a part, a write whose last bytes leave as the bound passes).
     */
    @Test
    fun boundedWriteTimeoutClosesConnection() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val peer = NonDrainingPeer.start()
            val client = TcpConnection.connect(Dial("localhost", peer.port), boundedConfig()).orReturn { error("no connection: $it") }
            try {
                peer.awaitAccepted()
                val first = client.writeOutcome(deadline, watchdog)
                assertTrue(first is WriteOutcome.Threw, "precondition: first bounded write should time out; got $first")
                val timedOut = describe(first)
                // The throw has to be the deadline expiring, not an immediate failure, so the write must have been
                // blocked for the deadline. One timer tick short is still the deadline: JS timers (and libuv's
                // millisecond loop clock under them) can fire up to 1 ms early against a monotonic clock, which
                // Node showed as "blocked for 999.917833ms" of a 1s deadline. A failure at once is off by orders
                // of magnitude more than that.
                assertTrue(
                    first.blockedFor >= deadline - TIMER_TICK,
                    "precondition: the write that threw must have been blocked for the whole $deadline deadline " +
                        "(to within one $TIMER_TICK timer tick); $timedOut",
                )
                val timeout =
                    assertIs<TransportFailure.Timeout.Write>(
                        (first.error as? TransportException)?.failure,
                        "precondition: a bounded write blocked past its deadline must end in its timeout; $timedOut",
                    )

                if (timeout.bytesTaken == 0L) {
                    assertEquals(
                        TcpConnectionLife.Open,
                        client.life(),
                        "no byte of the write that timed out had left, so the link goes on (RFC write §4); $timedOut",
                    )
                } else {
                    assertFalse(
                        client.life() == TcpConnectionLife.Open,
                        "connection stayed open after a bounded write-timeout with a part of the write out — the timeout must be " +
                            "destructive (auto-close) for writes (RFC write §4); $timedOut",
                    )
                    val second =
                        runCatching {
                            client.writeOrThrow("after-write-timeout".toReadBuffer(), deadline)
                        }
                    assertTrue(
                        second.exceptionOrNull().isClosedFailure(),
                        "a write after a destructive write-timeout should throw SocketClosedException, not " +
                            "${second.exceptionOrNull()?.let { it::class.simpleName } ?: "succeed"} (RFC write §4)",
                    )
                }
            } finally {
                client.abort()
                peer.close()
            }
        }

    /**
     * A caller's own deadline that expires while a bounded write is parked on back-pressure is the
     * caller's cancellation, not the write's timeout: it surfaces as that cancellation, never as a
     * [SocketTimeoutException] for a deadline that had not expired.
     */
    @Test
    fun enclosingDeadlineDuringBoundedWriteIsTheCallersCancellation() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            val peer = NonDrainingPeer.start()
            val config =
                TcpConfig.client(
                    TransportConfig.Default
                        .leaked()
                        .withWritePolicy(Deadline.Within(watchdog))
                        .withConnectTimeout(5.seconds),
                    options = clientOptions(),
                )
            val client = TcpConnection.connect(Dial("localhost", peer.port), config).orReturn { error("no connection: $it") }
            try {
                peer.awaitAccepted()
                val chunk = BufferFactory.Default.allocate((256 * 1024).bytes)
                val enclosing =
                    runCatching {
                        withTimeoutOrNull(deadline) {
                            while (true) {
                                chunk.position(0)
                                client.writeOrThrow(chunk, watchdog)
                            }
                        }
                    }
                assertTrue(
                    enclosing.isSuccess,
                    "the enclosing deadline expired during a $watchdog-bounded write and surfaced as " +
                        "${enclosing.exceptionOrNull()}, not as the caller's own timeout",
                )
            } finally {
                client.abort()
                peer.close()
            }
        }

    private fun describe(outcome: WriteOutcome.Threw): String =
        "the write threw ${outcome.error::class.simpleName}(${outcome.error.message}) after ${outcome.elapsed}, " +
            "${outcome.bytesBefore} bytes written, blocked for ${outcome.blockedFor}; cause: ${outcome.error.cause}"
}

private val TIMER_TICK = 1.milliseconds
