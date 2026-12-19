@file:OptIn(InternalDatagramLoopApi::class)

package com.ditchoom.testsuite.quic

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.connectQuic
import com.ditchoom.quic.read
import com.ditchoom.quic.send
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.connectionScope
import com.ditchoom.udp.AddressedDatagramChannel
import com.ditchoom.udp.DatagramHandler
import com.ditchoom.udp.ReceiveStep
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Shared **idle-timeout** test suite, on the real clock and a real socket on every platform: an idle connection times
 * out, and a read pending on it ends with the connection's local idle timeout ([ScopedRead.End.ConnectionEnded] with
 * [QuicConnectionEnd.TimedOut.Idle]) — not the peer's FIN, not the read's own deadline — and a parent's deadline that fires
 * during establishment stays the parent's cancellation.
 *
 * Everything else the suite used to wait out in real seconds (keepalive across many idle windows, the default stream read
 * deadline and the until-closed one, a stalled and a resumed handshake ending at their bound) is `QuicIdleTimeoutVirtualTests`
 * in the core's tests, with exact times on a virtual clock, which runs on every lane these suites run on.
 *
 * **Determinism.** The idle test asserts the *kind* of end, not a wall-clock value: if the idle timeout never fired,
 * the read would end at its own (longer) deadline instead, failing the test. It also forces which side's clock fires: the
 * client is deaf to the server, so the client's idle timer cannot be beaten by the server's forgetting the connection.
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
                            val channel = DeafenableChannel(UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral)))
                            try {
                                val server = SocketAddress(IpAddress("127.0.0.1"), Port(listener.port.number))
                                connectionScope {
                                    connectQuic(Quiche, channel, server, Host("localhost"), TEST_ALPN, opts, connectBound).fold(
                                        { connection ->
                                            try {
                                                idleOut(connection, channel, confirmLive)
                                            } finally {
                                                connection.close(Shutdown.Immediate)
                                            }
                                            Outcome.ok(Unit)
                                        },
                                        { Outcome.failed(it) },
                                    )
                                }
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
     * A **parent's** deadline that fires during establishment stays the parent's
     * cancellation, not this library's typed failure. Converting it would swallow a cancellation into a failure and
     * report a bound that never fired. It stays a real-socket test: it is about the connect call's own coroutine, whose
     * deadline is the caller's clock, which a virtual pair does not run.
     */
    @OptIn(ExperimentalDatagramApi::class)
    @Test
    fun aParentDeadlineFiringDuringEstablishmentStaysTheParentsCancellation() =
        runQuicTest {
            wrapTestBody {
                val silent = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
                try {
                    val parentDeadline = 1.seconds.scaled
                    val bound = 5.seconds.scaled // longer than the parent's, so only the parent's can fire
                    assertFailsWith<TimeoutCancellationException>(
                        "a parent withTimeout firing during establishment must surface as the PARENT's cancellation, not " +
                            "as a connect that failed at its own $bound bound",
                    ) {
                        withTimeout(parentDeadline) {
                            connectQuic(
                                Quiche,
                                Dial("127.0.0.1", silent.localAddress.port.number),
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

    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
        while (true) {
            var passed = false
            val step =
                inner.receiveStep { datagram ->
                    if (deaf.load()) {
                        dropped.incrementAndFetch()
                    } else {
                        passed = true
                        handler.handle(datagram)
                    }
                }
            if (step != ReceiveStep.Delivered || passed) return step
        }
    }
}
