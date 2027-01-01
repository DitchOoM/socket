package com.ditchoom.quic.quiche

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Deadline
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.receive
import com.ditchoom.io.testkit.contract.negotiated
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.harness.QuicHarnessConfig
import com.ditchoom.quic.readEach
import com.ditchoom.quic.write
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testkit.nothingHoldsUdpPort
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.testsuite.quic.QuicDatagramTestSuite
import com.ditchoom.testsuite.quic.QuicHarnessAvailability
import com.ditchoom.testsuite.quic.isAppleKNative
import com.ditchoom.testsuite.quic.quicHarnessAvailability
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.TrustedRoots
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * Harness-equivalent of [QuicIntegrationTests]. Connects to the local
 * `quic-echo` peer (UDP `QuicHarnessConfig.quicEchoPort`, default 14433)
 * instead of `cloudflare-quic.com:443` — under docker-compose on Linux, or
 * launched directly on the macos-latest runner (no Docker) for the Apple path.
 *
 * TLS trust is platform-specific (see the `applePinnedTrust` field). Non-Apple
 * targets connect with `certificateCheck = CertificateCheck.Skipped` and accept the peer cert directly
 * — we're exercising the QUIC client API surface (handshake, stream open,
 * write+read, multi-stream IDs), not cert validation. The Apple path PINS the
 * harness CA via [QuicClientOptions.trust], so quiche's BoringSSL
 * validates the chain against it as the sole anchor. The peer serves
 * `valid.crt` (SAN DNS:localhost), so Apple connects via `localhost` to satisfy
 * the hostname check.
 *
 * Tests gracefully skip when the harness isn't reachable (local dev
 * without Docker, CI fallback paths) — same withConnect-or-skip pattern
 * as the public-host tests this file replaces.
 */
class QuicHarnessIntegrationTests {
    private val bufferFactory = BufferFactory.deterministic()

    // Apple runs certificateCheck = CertificateCheck.Required.Default and PINS the harness CA via
    // TrustedRoots.Anchors, so quiche validates the chain against ca.crt as
    // the sole anchor. Other targets keep certificateCheck = CertificateCheck.Skipped and accept the
    // self-signed peer cert directly. No platform forces the asymmetry; it is
    // kept because it exercises the pinning path on a real target.
    private fun harnessTrust(): TrustedRoots =
        when (val pem = QuicHarnessConfig.caCertPem.takeIf { applePinnedTrust }) {
            null -> TrustedRoots.System
            else -> TrustedRoots.only(pem.toReadBuffer()).getOrElse { fail("$it") }
        }

    private val applePinnedTrust = isAppleKNative()
    private val quicOptions =
        QuicClientOptions.Default
            // ALPN must match what QuicEchoTestServer advertises — see
            // QuicEchoTestServer.kt's `applicationProtocols = listOf(ApplicationProtocol("test"))`.
            .withApplicationProtocols(listOf(ApplicationProtocol(QuicHarnessConfig.alpn)))
            // Pin the harness CA on Apple. caCertPem is null when the cert matrix wasn't generated — then Apple falls back to default
            // trust and gracefully SKIPs below rather than failing the build.
            .withCertificateCheck(
                if (applePinnedTrust) CertificateCheck.Required.Default.withRoots(harnessTrust()) else CertificateCheck.Skipped,
            ).withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)

    // Apple connects via the SAN-matching DNS name "localhost" (valid.crt has
    // DNS:localhost) so the hostname check passes; other targets use the
    // configured harness host (127.0.0.1).
    private val harnessHost = if (applePinnedTrust) "localhost" else QuicHarnessConfig.host
    private val connOptions = TransportConfig.Default.leaked().withBufferFactory(bufferFactory)

    // CI macOS QUIC handshakes against the JVM quic-echo peer run ~3–5s (cold
    // peer + shared-runner load) vs ~30ms locally, so a tight 5s connect timeout
    // flaked. Give the handshake generous headroom (well within the per-test
    // runTest budget); stream ops are fast once connected. (Issue #81.)
    private val connectTimeout = 20.seconds
    private val opTimeout = 10.seconds

    /**
     * Run [block] on a QUIC connection to the harness echo.
     *
     * Three outcomes that must never collapse into each other:
     *  - this lane cannot open a QUIC connection at all ([QuicHarnessAvailability.Unavailable]),
     *  - the connection could not be established ([QuicConnect.NotConnected]),
     *  - the body ran and failed — a **test failure**, which propagates.
     *
     * A connect answers its outcome as a value and a close never throws, so a body's failure reaches the test as it
     * was thrown and a harness that did not answer is never confused with a client that broke (#577).
     *
     * Both skip paths go through `recordSkip`, so they land in the skip inventory and a lane that
     * set `SOCKET_REQUIRE_ALL_TESTS` fails instead of going quietly green. The `harness OK` /
     * `harness SKIP:` lines are still printed verbatim because the CI interop audit greps them.
     */
    private suspend fun withHarness(block: suspend (QuicConnection) -> Unit) = runAgainstHarness(quicOptions, block)

    /** Drop-in replacement for [QuicIntegrationTests.handshake_completesSuccessfully]. */
    @Test
    fun harness_handshake_completesSuccessfully() =
        recordedTest(timeout = 60.seconds) {
            withContext(Dispatchers.Default) {
                withHarness { connection ->
                    assertEquals(ApplicationProtocol(QuicHarnessConfig.alpn), connection.handshake.applicationProtocol)
                }
            }
        }

    /** Drop-in replacement for [QuicIntegrationTests.openStream_returnsOpenStream]. */
    @Test
    fun harness_openStream_returnsOpenStream() =
        recordedTest(timeout = 60.seconds) {
            withContext(Dispatchers.Default) {
                withHarness { connection ->
                    val id = connection.openStream { this.id }.getOrElse { throw AssertionError("no stream: $it") }
                    assertTrue(id.isClientInitiated)
                    assertTrue(id.isBidirectional)
                }
            }
        }

    /** Drop-in replacement for [QuicIntegrationTests.multipleStreams_haveDistinctIds]. */
    @Test
    fun harness_multipleStreams_haveDistinctIds() =
        recordedTest(timeout = 60.seconds) {
            withContext(Dispatchers.Default) {
                withHarness { connection ->
                    val ids = List(3) { connection.open().getOrElse { throw AssertionError("no stream: $it") }.id }
                    assertEquals(listOf(QuicStreamId(0), QuicStreamId(4), QuicStreamId(8)), ids)
                }
            }
        }

    /**
     * Drop-in replacement for [QuicIntegrationTests.writeToStream_succeeds].
     *
     * Cloudflare expected `GET / HTTP/3\r\n\r\n` (HTTP/3 framing). The harness
     * echo doesn't speak HTTP/3 — it byte-echoes any stream payload — so any
     * non-empty buffer works.
     */
    @Test
    fun harness_writeToStream_succeeds() =
        recordedTest(timeout = 60.seconds) {
            withContext(Dispatchers.Default) {
                withHarness { connection ->
                    val written =
                        connection
                            .openStream {
                                send.seam.write(text(connection, "PING\n"), policy = Deadline.Within(opTimeout))
                            }.getOrElse { throw AssertionError("no stream: $it") }
                    assertEquals<StreamWrite>(StreamWrite.Written, written)
                }
            }
        }

    /**
     * Drop-in replacement for [QuicIntegrationTests.writeAndRead_serverResponds].
     *
     * The echo server *always* responds with exactly the bytes we sent, so the
     * assertion is the round trip itself.
     */
    @Test
    fun harness_writeAndRead_serverResponds() =
        recordedTest(timeout = 60.seconds) {
            withContext(Dispatchers.Default) {
                withHarness { connection ->
                    val payload = "PING\n"
                    val echoed =
                        connection
                            .openStream {
                                assertEquals<StreamWrite>(StreamWrite.Written, send.seam.write(text(connection, payload), SendEnd.Finish))
                                readAll(receive)
                            }.getOrElse { throw AssertionError("no stream: $it") }
                    assertEquals(payload, echoed)
                }
            }
        }

    // --- Unreliable datagrams (RFC 9221, issue #109) ---

    /** Same connect-or-skip contract as [withHarness], with datagrams enabled. The harness peer echoes datagrams. */
    private suspend fun withHarnessDatagrams(block: suspend (QuicConnection) -> Unit) =
        runAgainstHarness(quicOptions.withDatagrams(DatagramSupport.Enabled()), block)

    private suspend fun runAgainstHarness(
        options: QuicClientOptions,
        block: suspend (QuicConnection) -> Unit,
    ) {
        // Apple simulator launched via KGP's default `simctl spawn --standalone`, which runs
        // outside launchd_sim's network services. Not a flaky timeout; macOS K/N always runs it.
        when (val availability = quicHarnessAvailability()) {
            is QuicHarnessAvailability.Unavailable ->
                return recordSkip(QuicHarnessIntegrationTests::class, availability.reason, availability.gate)
            QuicHarnessAvailability.Available -> Unit
        }
        val peer = Dial(harnessHost, QuicHarnessConfig.quicEchoPort)
        // A peer that has answered no test and let one whole handshake time out is not there: the other tests skip as that one
        // did, at once. Once it has answered, a timeout is that test's own, and the next one asks again: CI fails a lane only
        // when every test skipped, so a single lost connect must never skip the rest.
        // A port nobody holds is the quiet peer, found at once: the dial would wait out a whole handshake to learn it.
        if (harnessPeer == HarnessPeer.NotAsked && nothingHoldsUdpPort(QuicHarnessConfig.quicEchoPort)) {
            println("[QuicHarnessIntegrationTests] harness SKIP: no socket holds UDP ${QuicHarnessConfig.quicEchoPort}")
            return recordSkip(
                QuicHarnessIntegrationTests::class,
                SkipReason.HarnessUnreachableFromDevice(
                    "$harnessHost:${QuicHarnessConfig.quicEchoPort}: no socket holds that UDP port, so no peer was started there " +
                        "(`harnessUp` starts it; a lane with HARNESS_DISABLED=true never does)",
                ),
                SkipGate.HostCannotProvideIt("a running quic-echo harness peer"),
            )
        }
        val run =
            when (val known = harnessPeer) {
                is HarnessPeer.NeverAnswered -> known.run
                HarnessPeer.NotAsked, HarnessPeer.Answered ->
                    connectQuicOnCore(peer, options, connOptions, connectTimeout, block).also { harnessPeer = known.after(it) }
            }
        when (run) {
            is QuicConnect.Connected -> println("[QuicHarnessIntegrationTests] harness OK")
            is QuicConnect.NotConnected -> {
                println("[QuicHarnessIntegrationTests] harness SKIP: $run")
                recordSkip(
                    QuicHarnessIntegrationTests::class,
                    SkipReason.HarnessUnreachableFromDevice(
                        "$harnessHost:${QuicHarnessConfig.quicEchoPort} did not complete a QUIC handshake. Tried by: " +
                            "this test process, to the out-of-process quic-echo peer the docker-compose harness " +
                            "publishes on the loopback of the same host (started by `harnessUp`; never started on a " +
                            "lane with HARNESS_DISABLED=true). Answer: $run",
                    ),
                    // Whether a quic-echo peer is listening is a fact about how the lane was
                    // provisioned, and no lane setting can make this test run without one: the Apple
                    // workflow sets HARNESS_DISABLED=true and never starts the peer, while also
                    // setting SOCKET_REQUIRE_ALL_TESTS=1 on three shards. Gating on the lane instead
                    // would make those three permanently red for a harness they deliberately do not
                    // run. The skip is still emitted and still counted, and the escalation for a lane
                    // that DOES provision the peer already lives outside this process: build-linux
                    // counts `harness OK` against `harness SKIP:` and fails the lane when every test
                    // skipped.
                    SkipGate.HostCannotProvideIt("a running quic-echo harness peer"),
                )
            }
        }
    }

    /**
     * Round-trips one unreliable datagram through the echo peer. Loopback with no
     * impairment doesn't drop a single datagram, so the echo assertion is
     * deterministic (same rationale as [QuicDatagramTestSuite]).
     */
    @Test
    fun harness_datagram_roundTrip() =
        recordedTest(timeout = 60.seconds) {
            withContext(Dispatchers.Default) {
                withHarnessDatagrams { connection ->
                    val payload = "hello dgram"
                    assertEquals<DatagramSend>(DatagramSend.Sent, connection.datagrams.negotiated().send(text(connection, payload)))
                    val received =
                        withTimeoutOrNull(opTimeout) {
                            connection.datagrams.negotiated().receive { it.unguarded().let { bytes -> bytes.readText(bytes.remaining()) } }
                        } ?: throw AssertionError("datagram echo timed out")
                    when (received) {
                        is DatagramReceipt.Received -> assertEquals(payload, received.value)
                        is DatagramReceipt.Closed -> throw AssertionError("no datagram echo: $received")
                    }
                }
            }
        }

    /**
     * Handles a SERVER-initiated stream (issue #112). The echo peer opens one stream toward
     * the client and writes a fixed greeting, exercising the path where peer-initiated
     * streams reach [QuicConnection.acceptEachStream] — what an HTTP/3 client needs for the server's
     * control + QPACK unidirectional streams.
     */
    @Test
    fun harness_acceptStream_receivesServerInitiatedStream() =
        recordedTest(timeout = 60.seconds) {
            withContext(Dispatchers.Default) {
                runAgainstHarness(quicOptions.withIncomingStreams(IncomingStreams.Accept())) { connection ->
                    coroutineScope {
                        val greeting = CompletableDeferred<String>()
                        val handling =
                            launch {
                                connection.acceptEachStream {
                                    when (this) {
                                        is QuicStream -> greeting.complete(readAll(this.receive))
                                        is QuicReceiveStream -> greeting.complete(readAll(this))
                                    }
                                }
                            }
                        val text =
                            withTimeoutOrNull(opTimeout) { greeting.await() } ?: throw AssertionError("no server-initiated stream arrived")
                        assertEquals("HELLO\n", text)
                        handling.cancel()
                    }
                }
            }
        }

    /** [text] in the connection's native memory, ready to send. */
    private fun text(
        connection: QuicConnection,
        text: String,
    ): ReadBuffer =
        connection.bufferFactory.allocate(text.length.bytes).apply {
            writeText(text)
            resetForRead()
        }

    /** Every byte of [receive] to its end, as text; a stream that ended any other way than the peer's FIN fails. */
    private suspend fun readAll(receive: QuicReceiveStream): String {
        val text = StringBuilder()
        val end = withTimeoutOrNull(opTimeout) { receive.seam.readEach { text.append(it.readText(it.remaining())) } }
        assertEquals<ScopedRead.NoData?>(ScopedRead.End.PeerFinished, end, "the stream ended so after '$text'")
        return text.toString()
    }
}

/** What this process's tests have learned of the harness's peer: one peer at one port, for all of them. */
private sealed interface HarnessPeer {
    data object NotAsked : HarnessPeer

    data object Answered : HarnessPeer

    class NeverAnswered(
        val run: QuicConnect.Failed,
    ) : HarnessPeer
}

private fun HarnessPeer.after(run: QuicConnect<*>): HarnessPeer =
    when {
        run is QuicConnect.Connected -> HarnessPeer.Answered
        this is HarnessPeer.NotAsked && run is QuicConnect.Failed && run.end is QuicConnectionEnd.TimedOut.Handshake ->
            HarnessPeer.NeverAnswered(run)
        else -> this
    }

@kotlin.concurrent.Volatile
private var harnessPeer: HarnessPeer = HarnessPeer.NotAsked
