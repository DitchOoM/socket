package com.ditchoom.testsuite.quic

import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.KeepAlivePolicy
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicCandidate
import com.ditchoom.quic.QuicCloseChoice
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicConnectionLife
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.connect
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.connect
import com.ditchoom.quic.read
import com.ditchoom.quic.send
import com.ditchoom.quic.session.QuicResumption
import com.ditchoom.quic.session.QuicSessionCache
import com.ditchoom.quic.session.QuicSessionKey
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicket
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.transport.ConnectionFailureReason
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.IpFamily
import com.ditchoom.transport.ResolvedAddress
import com.ditchoom.transport.Unreachable
import com.ditchoom.udp.AddressedDatagramChannel
import com.ditchoom.udp.DatagramReadResult
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Shared **idle-timeout / keepalive** test suite. Verifies the two halves of QUIC idle behaviour:
 *  - an idle connection times out, and a read pending on it ends with the connection's local idle timeout
 *    ([ScopedRead.End.ConnectionEnded] with [QuicConnectionEnd.TimedOut.Idle]) — not the peer's FIN, not the read's own
 *    deadline;
 *  - **keepalive resets the idle timer**: with [QuicOptions.keepAlive] below the idle timeout, an otherwise
 *    idle connection stays alive well past that timeout.
 * It also pins the stream-level read deadline ([QuicOptions.streamReadPolicy]) as independent of the connection's
 * idle timer, and a stalled handshake as a typed connect failure rather than the caller's cancellation.
 *
 * **Determinism.** The idle test asserts the *kind* of end, not a wall-clock value: if the idle timeout never fired,
 * the read would end at its own (longer) deadline instead, failing the test. It also forces which side's clock fires: the
 * client is deaf to the server, so the client's idle timer cannot be beaten by the server's forgetting the connection. The keepalive tests wait once for well
 * over the idle timeout, so a slower runner only strengthens them.
 */
abstract class QuicIdleTimeoutTestSuite {
    abstract fun testTlsConfig(): QuicTlsConfig

    /** Platform hook for skip-on-missing-native-lib (JVM converts `UnsatisfiedLinkError` to a skip). */
    protected open suspend fun wrapTestBody(block: suspend () -> Unit): Unit = block()

    private fun options(idleTimeout: Duration) =
        QuicOptions.Default
            .withPeerVerification(PeerVerification.Skipped)
            .withIdleTimeout(IdleTimeout.After(idleTimeout))
            .withTraceRing("idle-timeout")

    // ---- tests -------------------------------------------------------------------------------------

    /**
     * An idle connection must time out, and a read pending on it must say so: the server echoes, then never FINs; with
     * no traffic the idle timer fires and the client's pending read ends with the connection's local idle timeout.
     * [ScopedRead.End.PeerFinished] would claim the peer finished the stream, which it never did; the read's own
     * deadline, [READ_TIMEOUT], is five idle timeouts away.
     *
     * **The client's clock is the one that fires, by construction.** Once the connection is proven live the client's
     * channel is [deafened][DeafenableChannel.deafen]: nothing the server sends is delivered to the client again, so the
     * client's last receipt is fixed at that moment. The client then sends a probe, which restarts its idle timer at the
     * send (RFC 9000 §10.1) and reaches the server after it: the server's deadline is the probe's arrival plus the idle
     * timeout, later than the client's by the probe's transit, whatever a stalled runner does to either clock. Left
     * alone, the order was a race: a runner stall delayed the server's last reply 250 ms, the server idled out first and
     * forgot the connection, and the client's next probe was answered with a stateless reset (RFC 9000 §10.3), which ends
     * a connection as [QuicConnectionEnd.Network.NoErrorRecorded] (run 49559431540). That end is pinned where the
     * server's silence is forced, by the core's `StatelessResetTests`.
     */
    @OptIn(ExperimentalDatagramApi::class)
    @Test
    fun idleTimeoutFailsAPendingReadWithTheTypedClose() =
        // Budget covers several attempts: a warmup probe retries a fresh connection that came up wedged before the real
        // idle-out wait.
        runQuicTest(timeout = 50.seconds) {
            wrapTestBody {
                val opts = options(IDLE_TIMEOUT)
                withListener(testTlsConfig(), opts) { listener ->
                    val serving = launch { listener.serve { handleStreams(::echoStream) } }
                    try {
                        val connectBound = (READ_TIMEOUT + 5.seconds).scaled
                        withLiveAttempts(connectBound, reason = "idle-timeout connection never came up live") { confirmLive ->
                            val channel = DeafenableChannel(UdpSocket.bind("127.0.0.1"))
                            try {
                                val server = QuicCandidate(ResolvedAddress("127.0.0.1", IpFamily.V4), listener.port)
                                QuicConnection.connect(Quiche, channel, server, "localhost", TEST_ALPN, opts, connectBound).fold(
                                    { connection ->
                                        try {
                                            idleOut(connection, channel, confirmLive)
                                        } finally {
                                            connection.close(QuicCloseChoice.Immediate())
                                        }
                                        Outcome.ok(Unit)
                                    },
                                    { Outcome.failed(it) },
                                )
                            } finally {
                                channel.close()
                            }
                        }
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    /** The body of [idleTimeoutFailsAPendingReadWithTheTypedClose] on a [connection] over [channel]. */
    @OptIn(ExperimentalDatagramApi::class)
    private suspend fun idleOut(
        connection: QuicConnection,
        channel: DeafenableChannel,
        confirmLive: () -> Unit,
    ) {
        val (send, receive) = connection.openStream().orFail()
        // Warmup round-trip proves the connection isn't wedged; the idle-out assertion can only
        // surface after confirmLive() and is never retried.
        echoOnce(send, receive, "warmup").let { if (it != "warmup") retryConnection(it) }
        confirmLive()
        // Connection proven live: from here the server's packets are not delivered, and the probe below is the last
        // thing this side sends that restarts its idle timer. The server hears it, and answers into the void.
        channel.deafen()
        assertIs<StreamWrite.Written>(send.writeText("probe"), "the probe was not written")
        val noData =
            receive
                .seam
                .read(Deadline.Within(READ_TIMEOUT)) {
                    it.remaining()
                }.fold({ throw AssertionError("a read pending across the idle timeout delivered $it bytes") }, { it })
        val ended =
            assertIs<ScopedRead.End.ConnectionEnded>(
                noData,
                "the pending read ends with the connection, within $READ_TIMEOUT",
            )
        assertIs<QuicConnectionEnd.TimedOut.Idle>(
            ended.end,
            "the pending read must end in the local idle timeout that ended the connection",
        )
        assertTrue(channel.discarded > 0, "the server answered nothing the deaf client dropped, so the probe proved nothing")
    }

    /**
     * Reactive keepalive (RFC 9000 §10.1.2): with [QuicOptions.keepAlive] set below the idle timeout, an
     * **otherwise-idle** connection — no application traffic at all — stays alive past the idle timeout because the
     * connection schedules ack-eliciting PINGs on its own timer. The test primes the stream, goes fully idle once for
     * well over the idle timeout, then makes a single liveness round trip.
     */
    @Test
    fun activityKeepsConnectionAlivePastIdleTimeout() =
        runQuicTest(timeout = 50.seconds) {
            wrapTestBody {
                val opts =
                    options(
                        KEEPALIVE_IDLE,
                    ).withKeepAlive(KeepAlivePolicy.Every(KEEPALIVE_INTERVAL)).withStreamReadPolicy(Deadline.UntilClosed)
                assertSurvivesIdle(opts, KEEPALIVE_IDLE, KEEPALIVE_IDLE_WAIT, "keepalive connection never came up live")
            }
        }

    /**
     * Reactive keepalive must hold a connection alive across MANY idle-timeout windows, not just one extra interval past
     * the first: idle for over 4× the idle timeout with a keepalive interval 4× under it. No application traffic runs
     * during the wait — the ONLY thing keeping the connection alive is its own PING schedule.
     */
    @Test
    fun keepAliveSurvivesManyIdleTimeoutWindows() =
        runQuicTest(timeout = 40.seconds) {
            wrapTestBody {
                val opts =
                    options(
                        MANY_WINDOWS_IDLE_TIMEOUT,
                    ).withKeepAlive(KeepAlivePolicy.Every(MANY_WINDOWS_KEEPALIVE_INTERVAL)).withStreamReadPolicy(Deadline.UntilClosed)
                assertSurvivesIdle(
                    opts,
                    MANY_WINDOWS_IDLE_TIMEOUT,
                    MANY_WINDOWS_IDLE_WAIT,
                    "many-windows keepalive connection never came up live",
                )
            }
        }

    /**
     * Opens an echoing connection, proves it live, goes idle for [wait] — longer than [idleTimeout] — and asserts one
     * more round trip. A connection that died during the wait is retried fresh: a broken keepalive idle-closes on every
     * attempt and still fails, while an intermittent loopback flap clears on a fresh connection. A wrong echo is
     * corruption and fails unretried.
     *
     * [opts] sets [QuicOptions.streamReadPolicy], so the server's echo read waits on the connection alone: with the
     * default policy it ends at the fixed 15 s stream deadline, which a scaled [wait] passes, and the server's stream
     * is gone before the final round trip.
     */
    private suspend fun assertSurvivesIdle(
        opts: QuicOptions,
        idleTimeout: Duration,
        wait: Duration,
        reason: String,
    ) = withListener(testTlsConfig(), opts) { listener ->
        val serving = launch { listener.serve { handleStreams(::echoStream) } }
        try {
            withLiveQuicConnection(
                "127.0.0.1",
                listener.port,
                opts,
                timeout = (wait + 10.seconds).scaled,
                reason = reason,
            ) { connection, confirmLive ->
                val (send, receive) = connection.openStream().orFail()
                echoOnce(send, receive, "warmup").let { if (it != "warmup") retryConnection(it) }
                confirmLive()
                // Connection proven live — go completely idle for longer than the idle timeout.
                delay(wait)
                val echo = echoOnce(send, receive, "still-alive")
                if (echo.startsWith(NO_ECHO)) retryConnection(echo)
                assertEquals(
                    "still-alive",
                    echo,
                    "connection idle-closed despite keepalive after $wait (${wait / idleTimeout}x the idle timeout)",
                )
            }
        } finally {
            serving.cancel()
        }
    }

    /**
     * A stream's read deadline ([QuicReceiveStream.readPolicy]) is independent of the connection's idle timer. The
     * connection stays healthy throughout — its PINGs flow, and its idle timeout is past the silence — but a stream
     * whose peer writes once and then goes silent starves a read with the default policy at its deadline (15 s)
     * regardless of [QuicOptions.idleTimeout] / [QuicOptions.keepAlive], because a PING carries no stream data.
     * [QuicOptions.streamReadPolicy] defaults to `false`, so this is the default for every caller.
     */
    @Test
    fun oneSidedStreamSilenceStarvesTheDefaultReadPolicy() =
        runQuicTest(timeout = 45.seconds) {
            wrapTestBody {
                // streamReadPolicy unset: the request/response Bounded(15s) shape.
                val opts = options(STREAM_SILENCE_IDLE_TIMEOUT).withKeepAlive(KeepAlivePolicy.Every(STREAM_SILENCE_KEEPALIVE_INTERVAL))
                withListener(testTlsConfig(), opts) { listener ->
                    val serving = launch { listener.serve { handleStreams(::writeOnceThenGoSilent) } }
                    try {
                        withLiveQuicConnection(
                            "127.0.0.1",
                            listener.port,
                            opts,
                            timeout = (STREAM_SILENCE_WAIT + 15.seconds).scaled,
                            reason = "stream-silence connection never came up live",
                        ) { connection, confirmLive ->
                            val (send, receive) = connection.openStream().orFail()
                            send.writeText("hello") // opens the stream on the server
                            assertEquals(
                                "hi",
                                receive.readText(Deadline.Within(5.seconds.scaled)).getOrElse {
                                    throw AssertionError("expected the server's first write, got $it")
                                },
                            )
                            confirmLive()
                            // The connection is fine; this read consults the STREAM's own policy, which the connection's
                            // keepalive never touches — it must starve at the default 15-second deadline.
                            val starved =
                                receive.seam.read { it.remaining() }.fold(
                                    { throw AssertionError("the silent stream delivered $it bytes") },
                                    { it },
                                )
                            assertEquals<ScopedRead.NoData>(
                                ScopedRead.DeadlinePassed,
                                starved,
                                "the default Bounded(15s) stream readPolicy must starve this read while the connection itself " +
                                    "stayed healthy (its keepalive PINGs flowed all along)",
                            )
                            assertIs<QuicConnectionLife.Open>(connection.life(), "the connection under the starved stream is healthy")
                        }
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    /**
     * [QuicOptions.streamReadPolicy] switches every stream's read policy to "wait forever", delegating liveness to the
     * connection's own idle timer. The identical one-sided silence that starves the previous test's read must instead
     * simply wait here, and the peer's second write — sent only after the default 15-second deadline has long passed —
     * must still arrive.
     */
    @Test
    fun untilClosedStreamReadsSurviveOneSidedSilenceBeyondTheDefaultReadDeadline() =
        runQuicTest(timeout = 45.seconds) {
            wrapTestBody {
                // No keepalive, and an idle timeout longer than the silence: the read is held open by streamReadPolicy
                // alone, and no timer has to run on time (a test process once held for 9.8 s let a 2 s idle timeout fire).
                val opts = options(STREAM_SILENCE_IDLE_TIMEOUT).withStreamReadPolicy(Deadline.UntilClosed)
                withListener(testTlsConfig(), opts) { listener ->
                    val serving = launch { listener.serve { handleStreams(::writeTwiceWithLongGap) } }
                    try {
                        withLiveQuicConnection(
                            "127.0.0.1",
                            listener.port,
                            opts,
                            timeout = (STREAM_SILENCE_WAIT + 15.seconds).scaled,
                            reason = "persistent-stream connection never came up live",
                        ) { connection, confirmLive ->
                            connection
                                .openStream {
                                    send.writeText("hello")
                                    assertEquals(
                                        "hi",
                                        receive.readText(Deadline.Within(5.seconds.scaled)).getOrElse {
                                            throw AssertionError("expected the server's first write, got $it")
                                        },
                                    )
                                    confirmLive()
                                    val second =
                                        receive.readText().getOrElse {
                                            throw AssertionError(
                                                "streamReadPolicy did not hold the read open: $it",
                                            )
                                        }
                                    assertEquals("bye", second, "wrong payload arrived on the held-open read")
                                }.orFail()
                        }
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    /**
     * A handshake that stalls past the caller's bound — the bound being SHORTER than the idle timeout, the production
     * shape — answers [Unreachable] with [ConnectionFailureReason.Timeout], not the caller's cancellation and
     * not the idle timer.
     *
     * The peer is a UDP socket that is bound and never reads: the client's Initials land in a buffer nobody drains,
     * nothing ever comes back, and the handshake stalls — hermetically, on every platform, with no ICMP unreachable to
     * turn it into a different failure.
     */
    @OptIn(ExperimentalDatagramApi::class)
    @Test
    fun aHandshakeStalledPastTheCallersBoundFailsTypedNotAsTheCallersCancellation() =
        runQuicTest {
            wrapTestBody {
                val silent = UdpSocket.bind("127.0.0.1", 0)
                try {
                    val bound = 2.seconds.scaled
                    val started = TimeSource.Monotonic.markNow()
                    val connect =
                        QuicConnection.connect(
                            Quiche,
                            "127.0.0.1",
                            silent.localAddress.port,
                            TEST_ALPN,
                            options(STALLED_HANDSHAKE_IDLE),
                            within(bound),
                        ) {
                            throw AssertionError("unreachable: the peer never answers, so this block can never run")
                        }
                    val waited = started.elapsedNow()
                    val failed = assertIs<Unreachable>(connect.failure(), "a stalled handshake is a connect that answers Unreachable")
                    assertEquals(ConnectionFailureReason.Timeout, failed.why, "a stalled handshake ran out of time")
                    assertTrue(
                        waited < STALLED_HANDSHAKE_IDLE,
                        "the bound that fired must be the establishment deadline ($bound), not the idle timer, which is " +
                            "$STALLED_HANDSHAKE_IDLE away; it took $waited",
                    )
                } finally {
                    silent.close()
                }
            }
        }

    /**
     * A resumed handshake stalls at the caller's bound too, whatever idle timeout the ticket's server had: the parameters
     * a ticket remembers are 0-RTT's (RFC 9000 §7.4.1), and this connect sends none. [REMEMBERED_IDLE] would end it at
     * quiche's floor of three probe timeouts, 3 s before any round trip is measured, and the bound is past that.
     */
    @OptIn(ExperimentalDatagramApi::class)
    @Test
    fun aResumedHandshakeStalledPastTheCallersBoundIsNotEndedByTheTicketsIdleTimeout() =
        runQuicTest {
            wrapTestBody {
                val ticket = ticketOf(options(REMEMBERED_IDLE))
                val silent = UdpSocket.bind("127.0.0.1", 0)
                try {
                    val resuming = options(STALLED_HANDSHAKE_IDLE).withResumption(QuicResumption.Resume(ticket))
                    val started = TimeSource.Monotonic.markNow()
                    val connect =
                        QuicConnection.connect(Quiche, "127.0.0.1", silent.localAddress.port, TEST_ALPN, resuming, within(RESUMED_BOUND)) {
                            throw AssertionError("unreachable: the peer never answers, so this block can never run")
                        }
                    val waited = started.elapsedNow()
                    val failed = assertIs<Unreachable>(connect.failure(), "a stalled handshake is a connect that answers Unreachable")
                    assertEquals(ConnectionFailureReason.Timeout, failed.why, "a stalled handshake ran out of time")
                    assertTrue(
                        waited >= RESUMED_BOUND - DEADLINE_SLACK,
                        "only the establishment deadline ($RESUMED_BOUND) may end it: its idle timer is $STALLED_HANDSHAKE_IDLE " +
                            "away, and the $REMEMBERED_IDLE of the ticket's server (quiche's 3 s floor) was for 0-RTT, which it " +
                            "does not send; it ended after $waited",
                    )
                } finally {
                    silent.close()
                }
            }
        }

    /**
     * The control for [aHandshakeStalledPastTheCallersBoundFailsTypedNotAsTheCallersCancellation]: a **parent's** deadline that fires during establishment stays the parent's
     * cancellation, not this library's typed failure. Converting it would swallow a cancellation into a failure and
     * report a bound that never fired.
     */
    @OptIn(ExperimentalDatagramApi::class)
    @Test
    fun aParentDeadlineFiringDuringEstablishmentStaysTheParentsCancellation() =
        runQuicTest {
            wrapTestBody {
                val silent = UdpSocket.bind("127.0.0.1", 0)
                try {
                    val parentDeadline = 1.seconds.scaled
                    val bound = 5.seconds.scaled // longer than the parent's, so only the parent's can fire
                    assertFailsWith<TimeoutCancellationException>(
                        "a parent withTimeout firing during establishment must surface as the PARENT's cancellation, not " +
                            "as a connect that failed at its own $bound bound",
                    ) {
                        withTimeout(parentDeadline) {
                            QuicConnection.connect(
                                Quiche,
                                "127.0.0.1",
                                silent.localAddress.port,
                                TEST_ALPN,
                                options(STALLED_HANDSHAKE_IDLE),
                                within(bound),
                            ) {
                                throw AssertionError("unreachable: the peer never answers, so this block can never run")
                            }
                        }
                    }
                } finally {
                    silent.close()
                }
            }
        }

    // ---- helpers -----------------------------------------------------------------------------------

    /** A session ticket of a server that ran with [opts] and is gone. */
    private suspend fun ticketOf(opts: QuicOptions): QuicSessionTicket {
        val kept = CompletableDeferred<QuicSessionTicket>()
        val keeping = opts.withSessionStore(QuicSessionStore.Supplied(FirstTicket(kept)))
        return withListener(testTlsConfig(), opts) { listener ->
            val serving = launch { listener.serve { handleStreams(::echoStream) } }
            try {
                withConnection("127.0.0.1", listener.port, keeping, timeout = 10.seconds.scaled) { kept.await() }
            } finally {
                serving.cancel()
            }
        }
    }

    /** Completes [kept] with the first ticket a server issues, and offers none. */
    private class FirstTicket(
        private val kept: CompletableDeferred<QuicSessionTicket>,
    ) : QuicSessionCache {
        override fun take(server: QuicSessionKey): QuicSessionTicketState = QuicSessionTicketState.NotIssued

        override fun keep(
            server: QuicSessionKey,
            ticket: QuicSessionTicket,
        ) {
            kept.complete(ticket)
        }

        override fun restore(
            server: QuicSessionKey,
            ticket: QuicSessionTicket,
        ) = Unit
    }

    /** Writes "hi", then stays open but silent on the stream: the client's read must observe its own deadline. */
    private suspend fun writeOnceThenGoSilent(incoming: QuicIncomingStream) {
        val stream = assertIs<QuicStream>(incoming)
        stream.send.writeText("hi")
        delay((STREAM_SILENCE_WAIT + 10.seconds).scaled)
    }

    /** Writes "hi", stays silent for longer than the default 15-second stream deadline, then writes "bye". */
    private suspend fun writeTwiceWithLongGap(incoming: QuicIncomingStream) {
        val stream = assertIs<QuicStream>(incoming)
        stream.send.writeText("hi")
        delay(STREAM_SILENCE_WAIT)
        stream.send.writeText("bye", Finish.Yes)
    }

    /** Writes [payload] and answers the one chunk read back, or a [NO_ECHO] line saying why none came. */
    private suspend fun echoOnce(
        send: QuicSendStream,
        receive: QuicReceiveStream,
        payload: String,
    ): String {
        val wrote = send.writeText(payload)
        if (wrote !is StreamWrite.Written) return "$NO_ECHO: $wrote"
        return receive.readText(Deadline.Within(5.seconds.scaled)).fold({ it }, { "$NO_ECHO: $it" })
    }

    private companion object {
        /** What [echoOnce] answers when no echo came back. */
        private const val NO_ECHO = "no_echo"

        // Every value is `.scaled` (>= 1.0, uniform) so a loaded CI runner gets proportionally more
        // wall-clock without altering any timing relationship — see [Duration.scaled]. Ratios, not
        // absolutes, carry the assertions here.
        private val IDLE_TIMEOUT = 2.seconds.scaled
        private val READ_TIMEOUT = 10.seconds.scaled // 5× IDLE_TIMEOUT so a working idle-close fires first

        // The production default, and the timer that must NOT be the one ending the stalled handshake:
        // far longer than that test's 2s bound, so only the bound can fire inside runQuicTest's budget.
        private val STALLED_HANDSHAKE_IDLE = 30.seconds.scaled

        // Not `.scaled`: measured against quiche's fixed 3 s floor on an idle timeout before the first round trip.
        private val REMEMBERED_IDLE = 1.seconds
        private val RESUMED_BOUND = 5.seconds

        /** How early a deadline may fire against a mark taken just before the connect: the clock's granularity, not the bound's. */
        private val DEADLINE_SLACK = 100.milliseconds

        // Keepalive: the PING interval is kept a full 6× under the idle window. The previous 4s/1s (4×)
        // was two-sided — a scheduler-starved runner could delay the 1s PING past the 4s window and the
        // connection would idle-close (a false failure). At 6× even several consecutive starved intervals
        // still land a PING inside the window before the idle timer fires.
        private val KEEPALIVE_IDLE = 6.seconds.scaled
        private val KEEPALIVE_INTERVAL = 1.seconds.scaled // PING every 1 s — 5 s slack under the 6 s idle window
        private val KEEPALIVE_IDLE_WAIT = 9.seconds.scaled // idle 1.5× the window so a broken keepalive closes

        // Many-windows keepalive: short idle timeout + a keepalive interval a full 4x under it, held idle
        // for 4.5x the idle timeout — long enough for ~17 keepalive cycles, so a keepalive that only
        // survives its first extension (then reverts to closing on schedule) fails deterministically.
        private val MANY_WINDOWS_IDLE_TIMEOUT = 2.seconds.scaled
        private val MANY_WINDOWS_KEEPALIVE_INTERVAL = 500.milliseconds.scaled
        private val MANY_WINDOWS_IDLE_WAIT = 9.seconds.scaled // 4.5x MANY_WINDOWS_IDLE_TIMEOUT

        // One-sided stream silence: an idle timeout well past STREAM_SILENCE_WAIT, so the connection outlives the
        // silence even if the test process is held and no keepalive runs; a short one ended it on CI (run 47709946702).
        private val STREAM_SILENCE_IDLE_TIMEOUT = 60.seconds.scaled
        private val STREAM_SILENCE_KEEPALIVE_INTERVAL = 500.milliseconds.scaled

        // Deliberately NOT .scaled: a stream's default read deadline (15s) is a fixed production constant, not itself
        // scaled by testTimeScale() — this margin is measured against that fixed value.
        private val STREAM_SILENCE_WAIT = 18.seconds
    }
}

/**
 * A datagram channel that can be made deaf: after [deafen] every datagram it receives is dropped before its owner sees
 * it, while its sends go on. The client's end of a link that has gone one-way, with its last receipt fixed at that moment.
 */
@OptIn(ExperimentalDatagramApi::class, ExperimentalAtomicApi::class)
private class DeafenableChannel(
    private val inner: AddressedDatagramChannel,
) : AddressedDatagramChannel by inner {
    private val deaf = AtomicBoolean(false)
    private val dropped = AtomicInt(0)

    /** The datagrams that arrived after [deafen] and were dropped. */
    val discarded: Int get() = dropped.load()

    /** From now on every datagram received is dropped; the channel keeps sending. */
    fun deafen() = deaf.store(true)

    override suspend fun receive(): DatagramReadResult {
        while (true) {
            val read = inner.receive()
            if (read !is DatagramReadResult.Received || !deaf.load()) return read
            dropped.incrementAndFetch()
            read.datagram.payload.freeIfNeeded()
        }
    }

    override suspend fun receiveBatch(max: Int): List<DatagramReadResult> = listOf(receive())
}
