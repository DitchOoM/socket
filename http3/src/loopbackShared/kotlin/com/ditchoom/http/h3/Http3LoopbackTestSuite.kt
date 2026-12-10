package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.http.h3.client.H3
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.forHttp3Client
import com.ditchoom.http.h3.client.forHttp3Server
import com.ditchoom.http.h3.client.withHttp3Connection
import com.ditchoom.http.h3.server.Http3Server
import com.ditchoom.http.h3.server.Http3ServerExchange
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.http.h3.server.withHttp3Server
import com.ditchoom.http.h3.webtransport.WebTransportConnect
import com.ditchoom.http.h3.webtransport.WebTransportRefusal
import com.ditchoom.http.h3.webtransport.receive
import com.ditchoom.http.h3.webtransport.trySend
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.bind
import com.ditchoom.quic.connect
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.readEach
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testkit.scaled
import com.ditchoom.transport.ApplicationProtocol
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * In-process HTTP/3 **loopback** suite: a real [withHttp3Connection] client talking to a minimal
 * HTTP/3 server ([Http3LoopbackServer]) we hand-roll from the same codecs, both ends over a real
 * [QuicListener.bind] / [QuicConnection.connect] QUIC connection on `localhost`. This is the deterministic
 * end-to-end exercise the scripted `Http3ConnectionTests` and the gated
 * [Http3PublicEndpointInteropTests] (real internet) can't be: it proves request → HEADERS/DATA →
 * half-close → response HEADERS/DATA → FIN over genuine QUIC streams, with no network dependency.
 *
 * It also seeds the HTTP/3 **server** role — [Http3LoopbackServer] is the first server-side
 * implementation (control stream + SETTINGS, uni-stream draining, request decode, canned response).
 *
 * Platform-parameterized exactly like `:quic`'s `QuicServerTestSuite`: each platform that has
 * a working in-process QUIC server (JVM, linuxX64) subclasses this and supplies [testTlsConfig]
 * (cert/key paths) + [wrapTestBody] (skip when the native quiche binding is absent). JS has no QUIC
 * server, so it gets no subclass and runs nothing here.
 *
 * Lifecycle follows `QuicServerTestSuite`'s proven shape: the server accept loop runs in a launched
 * `serverJob`; and `finally { serverJob.cancel() }` plus `QuicListener.bind`'s block-boundary teardown
 * closes everything. The client always reads the full response body (and `close()`s the response)
 * before the block exits, so the response is fully delivered before teardown.
 *
 * **No settle delay before dialing** (issue #305). Every test here used to open with a `delay(100)`
 * "let the accept loop start" beat. It waited for nothing: `QuicListener.bind` (and `withHttp3Server`,
 * which wraps it and launches its accept job before running the block) has already **bound** by the
 * time the block runs, and every accepted connection queues in `ServerConnectionRegistry.acceptedDrivers`
 * — a `Channel.UNLIMITED` fed by the receive loop from the moment of bind. A client therefore cannot
 * arrive "too early" for the accept loop; the handler simply starts later, and `Http3LoopbackServer.serve`
 * cannot open its control stream *before* a client connects in any case, because it only runs on an
 * already-accepted connection. The bind is the only raceable event, and it is not raced here — nothing
 * in this suite puts `QuicListener.bind` inside a `launch` (see `QuicServerTestSuite`'s shared-port test
 * for the one shape that does, and the `CompletableDeferred` signal it uses instead of a guess).
 *
 * The delays that remain are the ones that are NOT stand-ins for an observable condition — see
 * [settleClientControlStream] — plus the poll intervals inside bounded reactive waits.
 */
abstract class Http3LoopbackTestSuite {
    /** Server cert + key for the in-process loopback server (platform-specific path resolution). */
    abstract fun testTlsConfig(): QuicTlsConfig

    /** Skip-on-missing-native-lib hook; JVM overrides to translate `UnsatisfiedLinkError` to a skip. */
    protected open suspend fun wrapTestBody(block: suspend () -> Unit): Unit = block()

    /**
     * Per-test failure diagnostics. Fresh per test (kotlin.test constructs the class per test method),
     * dumped by [runHttp3LoopbackTest] on any failure and silent otherwise — see
     * [Http3LoopbackDiagnostics] for why this exists.
     */
    internal val diagnostics = Http3LoopbackDiagnostics()

    /**
     * Where [Http3LoopbackDiagnostics.report] goes on a failure. `println` reaches the test XML's
     * `system-out` on every host platform, which CI already uploads. Android overrides this: an
     * instrumented test's stdout does NOT reach the Gradle-side test XML, so there the report goes to
     * logcat, which the emulator workflow captures.
     */
    internal open fun emitDiagnostics(report: String) = println(report)

    // `.forHttp3Server()` / `.forHttp3Client()` are applied to match exactly what the production
    // withHttp3Server / withHttp3Connection entry points apply at their boundary: the loopback SERVER
    // here is built on a raw QuicListener.bind, so without it it would run a transport config production never
    // uses (no incoming unidirectional streams on a client, QUIC's abort codes instead of HTTP/3's).
    //
    // trace: deterministic-replay capture (RFC_DETERMINISTIC_SIMULATION.md §5) into
    // [diagnostics]'s in-memory ring, dumped only when a test fails. BOTH ends are captured because
    // the failure this answers — a client-side connection close carrying the
    // NoError fallback (API-35 emulator, run 31027926910) — is exactly the question "did the client
    // die on its own, or did the server tear it down?". The single-sink convenience constructor is
    // deliberate on the server: every accepted connection interleaves onto one buffer, which is
    // aggregate diagnostics rather than per-connection replay, and interleaving is what shows which
    // end stopped first.
    private val serverQuicOptions =
        QuicOptions.Default
            .withPeerVerification(PeerVerification.Skipped)
            .withIdleTimeout(
                IdleTimeout.After(10.seconds.scaled),
            ).withTrace(Tracing.Captured(QuicTraceCapture(diagnostics.serverSink)))
            .forHttp3Server()

    private val clientQuicOptions =
        QuicOptions.Default
            .withPeerVerification(PeerVerification.Skipped)
            .withIdleTimeout(
                IdleTimeout.After(10.seconds.scaled),
            ).withTrace(Tracing.Captured(QuicTraceCapture(diagnostics.clientSink)))
            .forHttp3Client()

    // QUIC stream I/O is zero-copy: it reads each buffer's native address. On Kotlin/Native,
    // BufferFactory.Default allocates heap (no native memory), so frame/body buffers MUST come from
    // a native-memory-backed factory (deterministic()) — the same choice QuicServerTestSuite and the
    // live interop test make. Both the client (withHttp3Connection's bootstrap + request frames) and
    // the server (Http3LoopbackServer) allocate through this.
    private val connectionOptions = TransportConfig.Default.withBufferFactory(BufferFactory.deterministic())

    /** A native-memory (zero-copy-safe) buffer holding [s] as UTF-8, positioned for reading. */
    private fun textBuffer(s: String): PlatformBuffer =
        BufferFactory.deterministic().allocate(s.length.coerceAtLeast(1)).apply {
            writeText(s, Utf8.Strict)
            resetForRead()
        }

    /**
     * The one beat in this suite that is genuinely irreducible (issue #305 category 3): time for the
     * client's own **control / QPACK-encoder stream** bytes — MAX_PUSH_ID (RFC 9114 §7.2.7) or the
     * encoder instructions that install a dynamic-table entry (RFC 9204 §4.3) — to reach the server
     * before a request stream that depends on them.
     *
     * Call it only AFTER `peerSettings()`, which is the reactive half: that one awaits an observable
     * event (the server's SETTINGS arriving) and needs no beat. This covers the opposite direction, and
     * that direction has **no client-observable signal at all** — QUIC orders bytes within a stream but
     * gives no ordering *between* streams, so a request stream opened immediately after can overtake the
     * control stream, and HTTP/3 never acknowledges control frames at the application layer. So unlike
     * every other delay this file used to carry, this one is not a stand-in for a condition we could
     * await; there is nothing to await. Its absence shows up as a server that handles the request
     * without the push credit / dynamic entry — a missing push, or a static-only encoding.
     *
     * The 100 ms is uniform on purpose: the pre-#305 sites were split 50/100 with no stated reason, and
     * the larger of the two is the one that has never been observed to fall short here. Where the test
     * *can* be reactive instead, it is — [serverPushWindowRollsViaReIssuedMaxPushId] drives requests
     * until it observes the push rather than budgeting for the round trip.
     */
    private suspend fun settleClientControlStream() = delay(100.milliseconds.scaled)

    /**
     * Hold the client's HTTP/3 connection open until the server-side [signal] the test asserts on has
     * actually arrived, or until a bounded deadline expires (issue #305).
     *
     * Replaces a fixed `delay(300) // let the WT_CLOSE_SESSION capsule + FIN flush before teardown`.
     * The call sites sit at the end of a `withHttp3Connection` block, and leaving that block tears the
     * QUIC connection down — so a capsule the session has queued but whose datagram the driver has not
     * flushed yet dies with the connection, and the server never sees the close. The `CompletableDeferred`
     * the assertion already reads is exactly the "it arrived" evidence, so wait for THAT instead of
     * guessing how long a loaded runner needs to flush.
     *
     * The timeout is swallowed **on purpose**: the assertion after the block does its own bounded
     * `serverClose.await()`, so a genuinely lost capsule fails exactly as it did before this change,
     * while the common case now costs a round trip instead of a flat 300 ms.
     */
    private suspend fun awaitServerObserved(signal: CompletableDeferred<*>) {
        withTimeoutOrNull(5.seconds.scaled) { signal.await() }
    }

    // --- the 5.0 entry points as this suite calls them: a connect or serve that answers why not fails the test ---

    /** [com.ditchoom.http.h3.client.withHttp3Connection], its block's value, or the test fails with why there is none. */
    private suspend fun <R> withHttp3Connection(
        hostname: String,
        port: Int,
        quicOptions: QuicOptions,
        connectionOptions: TransportConfig,
        timeout: Duration,
        maxPushId: Long = -1,
        block: suspend Http3Connection.() -> R,
    ): R =
        com.ditchoom.http.h3.client
            .withHttp3Connection(hostname, port, quicOptions, connectionOptions.withConnectTimeout(timeout), maxPushId, block)
            .getOrElse { fail("HTTP/3 client to $hostname:$port not connected: $it") }

    /** [com.ditchoom.http.h3.server.withHttp3Server], its block's value, or the test fails with why nothing is served. */
    private suspend fun <R> withHttp3Server(
        port: Int,
        tlsConfig: QuicTlsConfig,
        quicOptions: QuicOptions,
        connectionOptions: TransportConfig,
        qpackCapacity: Long = 0,
        onRequest: suspend Http3ServerExchange.() -> Unit,
        block: suspend Http3Server.() -> R,
    ): R =
        com.ditchoom.http.h3.server
            .withHttp3Server(
                port = port,
                tlsConfig = tlsConfig,
                quicOptions = quicOptions,
                connectionOptions = connectionOptions,
                qpackCapacity = qpackCapacity,
                onRequest = onRequest,
                block = block,
            ).getOrElse { fail("HTTP/3 server not serving: $it") }

    /**
     * A raw QUIC server on [port] (both families) whose [LoopbackQuicServer.connections] hands every connection to
     * a handler, while [block] runs; the listener closes when [block] ends.
     */
    private suspend fun <R> withLoopbackQuicServer(
        port: Int,
        tlsConfig: QuicTlsConfig,
        quicOptions: QuicOptions,
        alpn: Alpn = H3,
        block: suspend LoopbackQuicServer.() -> R,
    ): R =
        QuicListener
            .bind(port, alpn, tlsConfig, quicOptions) {
                val listener = this
                coroutineScope { LoopbackQuicServer(listener, this).block() }
            }.getOrElse { fail("QUIC server not serving: $it") }

    @Test
    fun getRoundTripsThroughInProcessServer() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val server =
                    Http3LoopbackServer(connectionOptions, diagnostics = diagnostics) { request ->
                        assertEquals("GET", request.method)
                        assertEquals("/hello", request.path)
                        Http3LoopbackServer.Response(
                            status = 200,
                            headers = listOf(QpackHeaderField("content-type", "text/plain")),
                            body = "hello from h3 loopback",
                        )
                    }

                withLoopbackQuicServer(port = 0, tlsConfig = testTlsConfig(), quicOptions = serverQuicOptions) {
                    val serverJob = launch { connections { server.serve(this) } }
                    try {
                        val result =
                            withHttp3Connection(
                                "localhost",
                                port,
                                quicOptions = clientQuicOptions,
                                connectionOptions = connectionOptions,
                                timeout = 15.seconds.scaled,
                            ) {
                                val response = request(Http3Request(method = "GET", authority = "localhost", path = "/hello"))
                                try {
                                    val body = response.readFullBody()
                                    val text = body.readString(body.remaining(), Charset.UTF8)
                                    body.freeIfNeeded()
                                    Triple(response.status, response.headers, text)
                                } finally {
                                    response.close()
                                }
                            }
                        assertEquals(200, result.first)
                        assertEquals("hello from h3 loopback", result.third)
                        assertEquals("text/plain", result.second.firstOrNull { it.name == "content-type" }?.value)
                    } finally {
                        serverJob.cancel()
                    }
                }
            }
        }

    /**
     * Closing our own connection is not the server closing its control stream. Leaving the
     * [withHttp3Connection] block closes the QUIC connection with the router still parked on the server's
     * control and QPACK streams; those reads end with the connection's close, and the connection must
     * record no HTTP/3 violation for it.
     */
    @Test
    fun aLocalCloseRecordsNoCriticalStreamViolation() =
        runHttp3LoopbackTest {
            wrapTestBody {
                withHttp3Server(
                    port = 0,
                    tlsConfig = testTlsConfig(),
                    quicOptions = serverQuicOptions,
                    connectionOptions = connectionOptions,
                    qpackCapacity = 4096,
                    onRequest = { response.send(200) },
                ) {
                    val connection =
                        withHttp3Connection(
                            "localhost",
                            port,
                            quicOptions = clientQuicOptions,
                            connectionOptions = connectionOptions,
                            timeout = 15.seconds.scaled,
                        ) {
                            withTimeout(5.seconds.scaled) { peerSettings() }
                            diagnostics.registerConnection("C", this)
                            this
                        }
                    assertNull(
                        connection.connectionError,
                        "the client closed its own connection with the server's critical streams still open; " +
                            "their reads ending with that close is not the server closing a critical stream",
                    )
                }
            }
        }

    @Test
    fun postEchoesRequestBodyThroughInProcessServer() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val server =
                    Http3LoopbackServer(connectionOptions, diagnostics = diagnostics) { request ->
                        // Echo the request body back with a 201 — exercises the request DATA path
                        // on the server read side and the response DATA path on the client read side.
                        Http3LoopbackServer.Response(status = 201, body = "echo:${request.body}")
                    }

                withLoopbackQuicServer(port = 0, tlsConfig = testTlsConfig(), quicOptions = serverQuicOptions) {
                    val serverJob = launch { connections { server.serve(this) } }
                    try {
                        val (status, text) =
                            withHttp3Connection(
                                "localhost",
                                port,
                                quicOptions = clientQuicOptions,
                                connectionOptions = connectionOptions,
                                timeout = 15.seconds.scaled,
                            ) {
                                val payload = "ping-body"
                                val bodyBuf = BufferFactory.deterministic().allocate(payload.length)
                                bodyBuf.writeText(payload, Utf8.Strict)
                                bodyBuf.resetForRead()
                                try {
                                    val response =
                                        request(
                                            Http3Request(method = "POST", authority = "localhost", path = "/echo", body = bodyBuf),
                                        )
                                    try {
                                        val body = response.readFullBody()
                                        val out = body.readString(body.remaining(), Charset.UTF8)
                                        body.freeIfNeeded()
                                        response.status to out
                                    } finally {
                                        response.close()
                                    }
                                } finally {
                                    // request() is zero-copy and does not take ownership of the body buffer.
                                    bodyBuf.freeIfNeeded()
                                }
                            }
                        assertEquals(201, status)
                        assertEquals("echo:ping-body", text)
                    } finally {
                        serverJob.cancel()
                    }
                }
            }
        }

    @Test
    fun malformedFrameSequenceFromServer_abortsConnection() =
        runHttp3LoopbackTest {
            wrapTestBody {
                // Server sends a DATA frame before the response HEADERS — an invalid frame sequence
                // (RFC 9114 §4.1). Over a real QUIC connection the client must detect it and abort
                // the connection with H3_FRAME_UNEXPECTED.
                val server =
                    Http3LoopbackServer(connectionOptions, diagnostics = diagnostics) {
                        Http3LoopbackServer.Response(status = 200, body = "unreachable", dataBeforeHeaders = true)
                    }

                withLoopbackQuicServer(port = 0, tlsConfig = testTlsConfig(), quicOptions = serverQuicOptions) {
                    val serverJob = launch { connections { server.serve(this) } }
                    try {
                        diagnostics.mark("server up; dialing")
                        val code =
                            withHttp3Connection(
                                "localhost",
                                port,
                                quicOptions = clientQuicOptions,
                                connectionOptions = connectionOptions,
                                timeout = 15.seconds.scaled,
                            ) {
                                diagnostics.registerConnection("C", this)
                                diagnostics.mark("connected; sending the request the server will answer malformed")
                                val e =
                                    assertFailsWith<Http3StreamException> {
                                        request(Http3Request(method = "GET", authority = "localhost", path = "/"))
                                    }
                                diagnostics.mark("client raised ${e.violation}")
                                e.errorCode
                            }
                        assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, code)
                    } finally {
                        serverJob.cancel()
                    }
                }
            }
        }

    /**
     * #537: once this endpoint has aborted the connection over a violation, a further request fails
     * with **that violation**, not with whatever the closing transport happens to say.
     *
     * The mirror of #529's server arm. The first request trips H3_FRAME_UNEXPECTED (DATA before
     * HEADERS) and aborts the connection; the second must fail with the same typed
     * [Http3StreamException] the connection recorded — RED on `main`, where it surfaced as a
     * the connection's end from the stream open, or as `NoError` once the peer's close had landed.
     */
    @Test
    fun requestAfterTheClientAbortedTheConnection_failsWithTheRecordedViolation() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val server =
                    Http3LoopbackServer(connectionOptions, diagnostics = diagnostics) {
                        Http3LoopbackServer.Response(status = 200, body = "unreachable", dataBeforeHeaders = true)
                    }
                withLoopbackQuicServer(port = 0, tlsConfig = testTlsConfig(), quicOptions = serverQuicOptions) {
                    val serverJob = launch { connections { server.serve(this) } }
                    try {
                        diagnostics.mark("server up; dialing")
                        withHttp3Connection(
                            "localhost",
                            port,
                            quicOptions = clientQuicOptions,
                            connectionOptions = connectionOptions,
                            timeout = 15.seconds.scaled,
                        ) {
                            diagnostics.registerConnection("C", this)
                            diagnostics.mark("first request: the server answers malformed")
                            val first =
                                assertFailsWith<Http3StreamException> {
                                    request(Http3Request(method = "GET", authority = "localhost", path = "/"))
                                }
                            assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, first.errorCode)
                            val recorded = connectionError ?: fail("the violation must have aborted the connection: $first")
                            diagnostics.mark("connection aborted with ${recorded.violation}; issuing a second request")
                            val second =
                                assertFailsWith<Http3StreamException>(
                                    "a request on a connection this endpoint aborted must fail with the recorded " +
                                        "violation, not with the transport's close (#537)",
                                ) {
                                    request(Http3Request(method = "GET", authority = "localhost", path = "/again"))
                                }
                            assertEquals(recorded.violation, second.violation, "the second request must carry the recorded violation")
                            assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, second.errorCode)
                            diagnostics.mark("second request refused with the recorded violation")
                        }
                    } finally {
                        serverJob.cancel()
                    }
                }
            }
        }

    @Test
    fun clientAbortMidResponse_endsTheServerRoleWithoutFailingIt() =
        runHttp3LoopbackTest {
            wrapTestBody {
                // The same client-side contract as the test above, but with the SERVER's race outcome
                // pinned instead of left to the scheduler.
                //
                // In `malformedFrameSequenceFromServer_abortsConnection` the server writes a 4-byte
                // stray DATA frame, then HEADERS, then a short body — and the client's
                // H3_FRAME_UNEXPECTED abort is in flight the whole time. Whether the server finishes
                // writing before that close lands is pure timing, and both outcomes really happen: on
                // one commit the API-35 emulator won the race and was green while the slower API-29
                // lane lost it and was red. Losing it must be a normal end of the server role.
                //
                // Here the body is larger than the client's stream flow-control window, so the server
                // CANNOT finish: after `windowBytes` it blocks for credit that an aborting client will
                // never send. The close therefore always arrives with a write outstanding, which is the
                // path [Http3LoopbackServer.serve] absorbs. Without that arm this test fails every run
                // rather than one in N.
                val windowBytes = 16 * 1024L
                val server =
                    Http3LoopbackServer(connectionOptions, diagnostics = diagnostics) {
                        Http3LoopbackServer.Response(
                            status = 200,
                            body = "u".repeat((windowBytes * 4).toInt()),
                            dataBeforeHeaders = true,
                        )
                    }

                withLoopbackQuicServer(port = 0, tlsConfig = testTlsConfig(), quicOptions = serverQuicOptions) {
                    val serverJob = launch { connections { server.serve(this) } }
                    try {
                        val code =
                            withHttp3Connection(
                                "localhost",
                                port,
                                // Only the receive window is narrowed, and only for this test: it is what
                                // makes the server's write block, and it is a client-side limit so the
                                // server needs no special configuration to be caught mid-response.
                                quicOptions =
                                    clientQuicOptions.withFlowControl(
                                        FlowControl(
                                            initialMaxData = windowBytes,
                                            initialMaxStreamDataBidiLocal = windowBytes,
                                            initialMaxStreamDataBidiRemote = windowBytes,
                                            // Pinned, not left null: quiche auto-tunes a stream's
                                            // window upward as the receiver consumes, and a window
                                            // that grew past the body would let the server finish
                                            // and put the race back.
                                            maxConnectionWindow = windowBytes,
                                            maxStreamWindow = windowBytes,
                                        ),
                                    ),
                                connectionOptions = connectionOptions,
                                timeout = 15.seconds.scaled,
                            ) {
                                val e =
                                    assertFailsWith<Http3StreamException> {
                                        request(Http3Request(method = "GET", authority = "localhost", path = "/"))
                                    }
                                e.errorCode
                            }
                        assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, code)
                    } finally {
                        serverJob.cancel()
                    }
                }
            }
        }

    @Test
    fun malformedMessageFromServer_resetsStreamButConnectionSurvives() =
        runHttp3LoopbackTest {
            wrapTestBody {
                // "/bad" → a HEADERS frame with no :status (a malformed message, RFC 9114 §4.1.2):
                // the client resets that one stream with H3_MESSAGE_ERROR but keeps the connection,
                // so a follow-up request to "/good" on the SAME connection still succeeds.
                val server =
                    Http3LoopbackServer(connectionOptions, diagnostics = diagnostics) { request ->
                        if (request.path == "/bad") {
                            Http3LoopbackServer.Response(status = 200, body = "x", omitStatus = true)
                        } else {
                            Http3LoopbackServer.Response(status = 200, body = "good-body")
                        }
                    }

                withLoopbackQuicServer(port = 0, tlsConfig = testTlsConfig(), quicOptions = serverQuicOptions) {
                    val serverJob = launch { connections { server.serve(this) } }
                    try {
                        val (badCode, secondStatus, secondBody) =
                            withHttp3Connection(
                                "localhost",
                                port,
                                quicOptions = clientQuicOptions,
                                connectionOptions = connectionOptions,
                                timeout = 15.seconds.scaled,
                            ) {
                                val bad =
                                    assertFailsWith<Http3StreamException> {
                                        request(Http3Request(method = "GET", authority = "localhost", path = "/bad"))
                                    }
                                // A stream-scoped reset must NOT have aborted the whole connection.
                                assertNull(connectionError, "malformed message must reset the stream, not close the connection")
                                val response = request(Http3Request(method = "GET", authority = "localhost", path = "/good"))
                                try {
                                    val body = response.readFullBody()
                                    val text = body.readString(body.remaining(), Charset.UTF8)
                                    body.freeIfNeeded()
                                    Triple(bad.errorCode, response.status, text)
                                } finally {
                                    response.close()
                                }
                            }
                        assertEquals(Http3ErrorCode.MESSAGE_ERROR, badCode)
                        assertEquals(200, secondStatus)
                        assertEquals("good-body", secondBody)
                    } finally {
                        serverJob.cancel()
                    }
                }
            }
        }

    @Test
    fun dynamicQpackRoundTripsBothDirectionsAcrossRepeatedRequests() =
        runHttp3LoopbackTest {
            wrapTestBody {
                // Both ends advertise a usable QPACK dynamic table, so requests AND responses are
                // dynamically compressed. Repeating a request with the same custom header (and getting
                // the same custom response header back) drives entries into both dynamic tables and then
                // references them on later requests — exercising encoder + decoder, both directions, over
                // real QUIC. Decoding correctly across the repeats is the proof the dynamic path works.
                val server =
                    Http3LoopbackServer(connectionOptions, qpackCapacity = 4096, diagnostics = diagnostics) { request ->
                        val echoed = request.headers.firstOrNull { it.name == "x-client" }?.value
                        Http3LoopbackServer.Response(
                            status = 200,
                            headers = listOf(QpackHeaderField("x-server", "server-token")),
                            body = "echo:$echoed",
                        )
                    }

                withLoopbackQuicServer(port = 0, tlsConfig = testTlsConfig(), quicOptions = serverQuicOptions) {
                    val serverJob = launch { connections { server.serve(this) } }
                    try {
                        withHttp3Connection(
                            "localhost",
                            port,
                            quicOptions = clientQuicOptions,
                            connectionOptions = connectionOptions,
                            timeout = 15.seconds.scaled,
                        ) {
                            // Let the peer SETTINGS arrive so the client's encoder activates before requests.
                            withTimeout(5.seconds.scaled) { peerSettings() }
                            settleClientControlStream()
                            repeat(3) { i ->
                                val response =
                                    request(
                                        Http3Request(
                                            method = "GET",
                                            authority = "localhost",
                                            path = "/item-$i",
                                            headers = listOf(QpackHeaderField("x-client", "client-token")),
                                        ),
                                    )
                                try {
                                    val body = response.readFullBody()
                                    val text = body.readString(body.remaining(), Charset.UTF8)
                                    body.freeIfNeeded()
                                    assertEquals(200, response.status, "request $i status")
                                    assertEquals(
                                        "server-token",
                                        response.headers.firstOrNull { it.name == "x-server" }?.value,
                                        "request $i x-server",
                                    )
                                    assertEquals("echo:client-token", text, "request $i body (server decoded our x-client)")
                                } finally {
                                    response.close()
                                }
                            }
                            assertNull(connectionError, "dynamic QPACK exchange must not raise a connection error")
                        }
                    } finally {
                        serverJob.cancel()
                    }
                }
            }
        }

    @Test
    fun serverPushDeliversPromisedResponse() =
        runHttp3LoopbackTest {
            wrapTestBody {
                // For GET /index.html the server promises + pushes /style.css. The client enables push
                // (maxPushId = 8) and consumes the pushed response off the `pushes` flow alongside the
                // main response — exercising MAX_PUSH_ID, PUSH_PROMISE on the request stream, the push
                // stream, and promise↔stream correlation, end-to-end over real QUIC.
                val server =
                    Http3LoopbackServer(
                        connectionOptions,
                        diagnostics = diagnostics,
                        serverPushes = { request ->
                            if (request.path == "/index.html") {
                                listOf(
                                    Http3LoopbackServer.Push(
                                        authority = "localhost",
                                        path = "/style.css",
                                        response =
                                            Http3LoopbackServer.Response(
                                                status = 200,
                                                headers = listOf(QpackHeaderField("content-type", "text/css")),
                                                body = "body{color:red}",
                                            ),
                                    ),
                                )
                            } else {
                                emptyList()
                            }
                        },
                    ) { Http3LoopbackServer.Response(status = 200, body = "<html>") }

                withLoopbackQuicServer(port = 0, tlsConfig = testTlsConfig(), quicOptions = serverQuicOptions) {
                    val serverJob = launch { connections { server.serve(this) } }
                    try {
                        val result =
                            withHttp3Connection(
                                "localhost",
                                port,
                                quicOptions = clientQuicOptions,
                                connectionOptions = connectionOptions,
                                timeout = 15.seconds.scaled,
                                maxPushId = 8,
                            ) {
                                // Let our MAX_PUSH_ID reach the server before it handles the request, so it
                                // knows push is allowed (it decides per-request whether to push).
                                withTimeout(5.seconds.scaled) { peerSettings() }
                                settleClientControlStream()
                                // Collect the first push concurrently — the promise arrives during request().
                                val pushDeferred = async { withTimeout(10.seconds.scaled) { pushes.first() } }
                                val response = request(Http3Request(method = "GET", authority = "localhost", path = "/index.html"))
                                val mainBody = response.readFullBody()
                                val mainText = mainBody.readString(mainBody.remaining(), Charset.UTF8)
                                mainBody.freeIfNeeded()
                                response.close()

                                val push = pushDeferred.await()
                                val pushResponse = withTimeout(10.seconds.scaled) { push.response() }
                                val pushBody = pushResponse.readFullBody()
                                val pushText = pushBody.readString(pushBody.remaining(), Charset.UTF8)
                                pushBody.freeIfNeeded()
                                val contentType = pushResponse.headers.firstOrNull { it.name == "content-type" }?.value
                                pushResponse.close()
                                assertNull(connectionError, "server push must not raise a connection error")
                                PushResult(mainText, push.promisedRequest.path, pushResponse.status, pushText, contentType)
                            }
                        assertEquals("<html>", result.mainBody)
                        assertEquals("/style.css", result.promisedPath)
                        assertEquals(200, result.pushStatus)
                        assertEquals("body{color:red}", result.pushBody)
                        assertEquals("text/css", result.pushContentType)
                    } finally {
                        serverJob.cancel()
                    }
                }
            }
        }

    @Test
    fun productionServerInitiatedPush() =
        runHttp3LoopbackTest {
            wrapTestBody {
                // The PRODUCTION server (withHttp3Server) initiates a push: for GET /index.html its
                // handler calls exchange.push("/style.css") { … }, sending a PUSH_PROMISE on the request
                // stream + a push stream. The real client (push enabled) receives it on `pushes`.
                withHttp3Server(
                    port = 0,
                    tlsConfig = testTlsConfig(),
                    quicOptions = serverQuicOptions,
                    connectionOptions = connectionOptions,
                    onRequest = {
                        if (request.path == "/index.html") {
                            push(path = "/style.css") {
                                val css = textBuffer("body{color:green}")
                                try {
                                    send(200, listOf(QpackHeaderField("content-type", "text/css")), css)
                                } finally {
                                    css.freeIfNeeded()
                                }
                            }
                        }
                        val html = textBuffer("<html>")
                        try {
                            response.send(200, body = html)
                        } finally {
                            html.freeIfNeeded()
                        }
                    },
                ) {
                    val result =
                        withHttp3Connection(
                            "localhost",
                            port,
                            quicOptions = clientQuicOptions,
                            connectionOptions = connectionOptions,
                            timeout = 15.seconds.scaled,
                            maxPushId = 8,
                        ) {
                            // Let our MAX_PUSH_ID reach the server before it handles the request.
                            withTimeout(5.seconds.scaled) { peerSettings() }
                            settleClientControlStream()
                            val pushDeferred = async { withTimeout(10.seconds.scaled) { pushes.first() } }
                            val r = request(Http3Request(method = "GET", authority = "localhost", path = "/index.html"))
                            val htmlBody = r.readFullBody()
                            val htmlText = htmlBody.readString(htmlBody.remaining(), Charset.UTF8)
                            htmlBody.freeIfNeeded()
                            r.close()

                            val push = pushDeferred.await()
                            val pushResponse = withTimeout(10.seconds.scaled) { push.response() }
                            val pb = pushResponse.readFullBody()
                            val pText = pb.readString(pb.remaining(), Charset.UTF8)
                            pb.freeIfNeeded()
                            val ct = pushResponse.headers.firstOrNull { it.name == "content-type" }?.value
                            pushResponse.close()
                            assertNull(connectionError, "server-initiated push must not raise a connection error")
                            PushResult(htmlText, push.promisedRequest.path, pushResponse.status, pText, ct)
                        }
                    assertEquals("<html>", result.mainBody)
                    assertEquals("/style.css", result.promisedPath)
                    assertEquals(200, result.pushStatus)
                    assertEquals("body{color:green}", result.pushBody)
                    assertEquals("text/css", result.pushContentType)
                }
            }
        }

    @Test
    fun productionServerPushesMultipleConcurrently() =
        runHttp3LoopbackTest {
            wrapTestBody {
                // The handler pushes THREE resources for one request; since push bodies stream
                // concurrently (the handler isn't blocked on each), all three promises + responses must
                // still arrive. Proves the concurrent push-write path.
                withHttp3Server(
                    port = 0,
                    tlsConfig = testTlsConfig(),
                    quicOptions = serverQuicOptions,
                    connectionOptions = connectionOptions,
                    onRequest = {
                        if (request.path == "/index.html") {
                            repeat(3) { i ->
                                push(path = "/asset-$i.css") {
                                    val b = textBuffer("asset-$i")
                                    try {
                                        send(200, body = b)
                                    } finally {
                                        b.freeIfNeeded()
                                    }
                                }
                            }
                        }
                        val html = textBuffer("<html>")
                        try {
                            response.send(200, body = html)
                        } finally {
                            html.freeIfNeeded()
                        }
                    },
                ) {
                    val paths =
                        withHttp3Connection(
                            "localhost",
                            port,
                            quicOptions = clientQuicOptions,
                            connectionOptions = connectionOptions,
                            timeout = 15.seconds.scaled,
                            maxPushId = 8,
                        ) {
                            withTimeout(5.seconds.scaled) { peerSettings() }
                            settleClientControlStream()
                            val collected = async { withTimeout(10.seconds.scaled) { pushes.take(3).toList() } }
                            val r = request(Http3Request(method = "GET", authority = "localhost", path = "/index.html"))
                            r.readFullBody().freeIfNeeded()
                            r.close()
                            val received = collected.await()
                            received.forEach { p ->
                                val pr = withTimeout(10.seconds.scaled) { p.response() }
                                pr.readFullBody().freeIfNeeded()
                                pr.close()
                            }
                            received.map { it.promisedRequest.path }.sorted()
                        }
                    assertEquals(listOf("/asset-0.css", "/asset-1.css", "/asset-2.css"), paths)
                }
            }
        }

    @Test
    fun serverPushWindowRollsViaReIssuedMaxPushId() =
        runHttp3LoopbackTest {
            wrapTestBody {
                // maxPushId = 0 advertises room for exactly ONE push (id 0). The server pushes one
                // resource per request; the client must re-issue MAX_PUSH_ID as it observes push ids,
                // or the server runs out of credit after id 0. Receiving more than one push proves the
                // rolling-window re-issue (RFC 9114 §7.2.7) works end-to-end.
                val server =
                    Http3LoopbackServer(
                        connectionOptions,
                        diagnostics = diagnostics,
                        serverPushes = { request ->
                            listOf(
                                Http3LoopbackServer.Push(
                                    authority = "localhost",
                                    path = "${request.path}.css",
                                    response = Http3LoopbackServer.Response(status = 200, body = "css"),
                                ),
                            )
                        },
                    ) { Http3LoopbackServer.Response(status = 200, body = "ok") }

                withLoopbackQuicServer(port = 0, tlsConfig = testTlsConfig(), quicOptions = serverQuicOptions) {
                    val serverJob = launch { connections { server.serve(this) } }
                    try {
                        val pushCount =
                            withHttp3Connection(
                                "localhost",
                                port,
                                quicOptions = clientQuicOptions,
                                connectionOptions = connectionOptions,
                                timeout = 15.seconds.scaled,
                                maxPushId = 0,
                            ) {
                                withTimeout(5.seconds.scaled) { peerSettings() }
                                settleClientControlStream()
                                val received = mutableListOf<Long>()
                                val collector =
                                    launch {
                                        pushes.collect {
                                            received += it.pushId
                                            it.cancel()
                                        }
                                    }
                                // Drive requests until the window demonstrably rolls (>= 2 distinct pushes),
                                // waiting REACTIVELY for each push rather than on a fixed sleep budget: a slow
                                // CI runner can take well over 100ms to round-trip the re-issued MAX_PUSH_ID,
                                // which made the old `delay(120)` version flaky. A working re-issue yields one
                                // push per request and reaches 2 in a couple of iterations; a broken re-issue
                                // never gets a second push, so the iteration cap is hit and the assert below
                                // fails deterministically (instead of passing or hanging on timing).
                                var i = 0
                                while (received.size < 2 && i < 6) {
                                    val before = received.size
                                    val r = request(Http3Request(method = "GET", authority = "localhost", path = "/p$i"))
                                    r.readFullBody().freeIfNeeded()
                                    r.close()
                                    i++
                                    // Wait up to 3s for this request's push to be observed before the next one.
                                    withTimeoutOrNull(3.seconds.scaled) { while (received.size == before) delay(20) }
                                }
                                collector.cancel()
                                received.size
                            }
                        // Without re-issue the server could push only id 0 (one push); > 1 proves the window rolled.
                        assertTrue(pushCount >= 2, "expected the push window to roll past the initial credit; got $pushCount pushes")
                    } finally {
                        serverJob.cancel()
                    }
                }
            }
        }

    @Test
    fun productionServerRole_getAndPostRoundTrip() =
        runHttp3LoopbackTest {
            wrapTestBody {
                // The PRODUCTION server role (`withHttp3Server` + Http3ServerConnection) answering a real
                // `withHttp3Connection` client: GET returns headers+body, POST echoes the request body via
                // the streaming Http3ServerRequest.readFullBody / Http3ServerResponse.send path.
                withHttp3Server(
                    port = 0,
                    tlsConfig = testTlsConfig(),
                    quicOptions = serverQuicOptions,
                    connectionOptions = connectionOptions,
                    onRequest = {
                        when (request.method) {
                            "GET" -> {
                                val body = textBuffer("hi from the h3 server")
                                try {
                                    response.send(200, listOf(QpackHeaderField("content-type", "text/plain")), body)
                                } finally {
                                    body.freeIfNeeded()
                                }
                            }
                            "POST" -> {
                                val reqBody = request.readFullBody()
                                val echo = "echo:" + reqBody.readString(reqBody.remaining(), Charset.UTF8)
                                reqBody.freeIfNeeded()
                                val out = textBuffer(echo)
                                try {
                                    response.send(201, body = out)
                                } finally {
                                    out.freeIfNeeded()
                                }
                            }
                            else -> response.send(404)
                        }
                    },
                ) {
                    val result =
                        withHttp3Connection("localhost", port, clientQuicOptions, connectionOptions, 15.seconds.scaled) {
                            val g = request(Http3Request(method = "GET", authority = "localhost", path = "/hi"))
                            val gBody = g.readFullBody()
                            val gText = gBody.readString(gBody.remaining(), Charset.UTF8)
                            gBody.freeIfNeeded()
                            val gOut = Triple(g.status, gText, g.headers.firstOrNull { it.name == "content-type" }?.value)
                            g.close()

                            val reqBuf = textBuffer("server-echo-me")
                            val p =
                                try {
                                    request(Http3Request(method = "POST", authority = "localhost", path = "/echo", body = reqBuf))
                                } finally {
                                    reqBuf.freeIfNeeded()
                                }
                            val pBody = p.readFullBody()
                            val pText = pBody.readString(pBody.remaining(), Charset.UTF8)
                            pBody.freeIfNeeded()
                            val pStatus = p.status
                            p.close()
                            ServerRoleResult(gOut.first, gOut.second, gOut.third, pStatus, pText)
                        }
                    assertEquals(200, result.getStatus)
                    assertEquals("hi from the h3 server", result.getBody)
                    assertEquals("text/plain", result.getContentType)
                    assertEquals(201, result.postStatus)
                    assertEquals("echo:server-echo-me", result.postBody)
                }
            }
        }

    @Test
    fun productionServerRole_dynamicQpackRoundTrip() =
        runHttp3LoopbackTest {
            wrapTestBody {
                // The production server with dynamic QPACK (capacity 4096): it decodes the client's
                // dynamically-compressed request header and compresses its own response header back,
                // across repeated requests that drive entries into both dynamic tables.
                withHttp3Server(
                    port = 0,
                    tlsConfig = testTlsConfig(),
                    quicOptions = serverQuicOptions,
                    connectionOptions = connectionOptions,
                    qpackCapacity = 4096,
                    onRequest = {
                        val echoed = request.headers.firstOrNull { it.name == "x-client" }?.value
                        val out = textBuffer("echo:$echoed")
                        try {
                            response.send(200, listOf(QpackHeaderField("x-server", "server-token")), out)
                        } finally {
                            out.freeIfNeeded()
                        }
                    },
                ) {
                    diagnostics.mark("server up; dialing")
                    withHttp3Connection("localhost", port, clientQuicOptions, connectionOptions, 15.seconds.scaled) {
                        // #291: when this connection aborts itself on a protocol violation, the test only
                        // ever sees the opaque `ApplicationError(514)` its next openStream throws. The
                        // typed violation is sitting right here in connectionError — register so the
                        // failure report prints which of the four QPACK decoder-stream violations it was.
                        diagnostics.registerConnection("C", this)
                        diagnostics.mark("connected; awaiting peer SETTINGS")
                        withTimeout(5.seconds.scaled) { peerSettings() }
                        settleClientControlStream()
                        repeat(3) { i ->
                            diagnostics.mark("request $i: opening")
                            val response =
                                request(
                                    Http3Request(
                                        method = "GET",
                                        authority = "localhost",
                                        path = "/item-$i",
                                        headers = listOf(QpackHeaderField("x-client", "client-token")),
                                    ),
                                )
                            try {
                                diagnostics.mark("request $i: reading body")
                                val body = response.readFullBody()
                                val text = body.readString(body.remaining(), Charset.UTF8)
                                body.freeIfNeeded()
                                assertEquals(200, response.status, "request $i status")
                                assertEquals(
                                    "server-token",
                                    response.headers.firstOrNull { it.name == "x-server" }?.value,
                                    "request $i x-server",
                                )
                                assertEquals("echo:client-token", text, "request $i body")
                            } finally {
                                diagnostics.mark("request $i: closing response")
                                response.close()
                            }
                        }
                        diagnostics.mark("all requests done; checking connectionError")
                        assertNull(connectionError, "production server dynamic-QPACK exchange must not raise a connection error")
                    }
                }
            }
        }

    @Test
    fun clientReceivesServerSettings() =
        runHttp3LoopbackTest {
            wrapTestBody {
                // The server opens its control stream + SETTINGS first thing; assert the client's
                // peer-stream router decodes them. Validates the server→client control direction.
                val server =
                    Http3LoopbackServer(
                        connectionOptions,
                        diagnostics = diagnostics,
                    ) { Http3LoopbackServer.Response(status = 200, body = "ok") }

                withLoopbackQuicServer(port = 0, tlsConfig = testTlsConfig(), quicOptions = serverQuicOptions) {
                    val serverJob = launch { connections { server.serve(this) } }
                    try {
                        val settings =
                            withHttp3Connection(
                                "localhost",
                                port,
                                quicOptions = clientQuicOptions,
                                connectionOptions = connectionOptions,
                                timeout = 15.seconds.scaled,
                            ) {
                                withTimeout(5.seconds.scaled) { peerSettings() }
                            }
                        // Our server advertises a static-table-only QPACK config (capacity 0).
                        assertEquals(0L, settings.qpackMaxTableCapacity)
                        assertEquals(0L, settings.qpackBlockedStreams)
                    } finally {
                        serverJob.cancel()
                    }
                }
            }
        }

    // --- WebTransport: refused, typed, in this release ---

    /**
     * WebTransport is not in this release: a client's [Http3Connection.connectWebTransport] answers
     * [WebTransportConnect.Refused] with [WebTransportRefusal.NotInThisRelease] at once and sends nothing, and
     * the connection serves its next request as if it had never been asked.
     */
    @Test
    fun webTransport_isRefusedTypedAndTheConnectionServesOn() =
        runHttp3LoopbackTest {
            wrapTestBody {
                withHttp3Server(
                    port = 0,
                    tlsConfig = testTlsConfig(),
                    quicOptions = serverQuicOptions,
                    connectionOptions = connectionOptions,
                    onRequest = { response.send(204) },
                ) {
                    val (answer, status) =
                        withHttp3Connection(
                            "localhost",
                            port,
                            quicOptions = clientQuicOptions,
                            connectionOptions = connectionOptions,
                            timeout = 15.seconds.scaled,
                        ) {
                            val answer = connectWebTransport(authority = "localhost", path = "/wt")
                            val response = request(Http3Request(method = "GET", authority = "localhost", path = "/after"))
                            try {
                                answer to response.status
                            } finally {
                                response.close()
                            }
                        }
                    val refused = assertIs<WebTransportConnect.Refused>(answer)
                    assertEquals(WebTransportRefusal.NotInThisRelease, refused.refusal)
                    assertEquals(204, status, "the connection serves on after the refusal")
                }
            }
        }

    // --- Composable server middleware (Http3RequestFilter + then) over the existing onRequest handler ---

    @Test
    fun requestFilters_composeAroundHandlerAndShortCircuit() =
        runHttp3LoopbackTest {
            wrapTestBody {
                // Two filters composed in front of the real handler, handed straight to onRequest:
                //  - `observe` is an AROUND filter — it records the path then calls the inner handler.
                //  - `requireToken` SHORT-CIRCUITS — no x-token header ⇒ it sends 401 and never calls next,
                //    so the handler doesn't run. With the header it delegates through.
                // Observations cross coroutine/thread boundaries, so they go through a Channel (thread-safe),
                // not a shared var. The wire-observed status/body alone prove the short-circuit.
                val observed = Channel<String>(Channel.UNLIMITED)
                val observe: Http3RequestFilter = { next ->
                    {
                        observed.trySend(request.path)
                        next(this)
                    }
                }
                val requireToken: Http3RequestFilter = { next ->
                    {
                        if (request.headers.any { it.name == "x-token" }) {
                            next(this)
                        } else {
                            response.send(401) // short-circuit: inner handler never runs
                        }
                    }
                }
                val handler: Http3RequestHandler = {
                    val body = textBuffer("ok:${request.path}")
                    try {
                        response.send(200, body = body)
                    } finally {
                        body.freeIfNeeded()
                    }
                }

                withHttp3Server(
                    port = 0,
                    tlsConfig = testTlsConfig(),
                    quicOptions = serverQuicOptions,
                    connectionOptions = connectionOptions,
                    onRequest = observe.then(requireToken).then(handler),
                ) {
                    val result =
                        withHttp3Connection("localhost", port, clientQuicOptions, connectionOptions, 15.seconds.scaled) {
                            // 1) with the token → passes both filters → handler → 200 + body.
                            val ok =
                                request(
                                    Http3Request(
                                        method = "GET",
                                        authority = "localhost",
                                        path = "/ok",
                                        headers = listOf(QpackHeaderField("x-token", "secret")),
                                    ),
                                )
                            val okBody = ok.readFullBody()
                            val okText = okBody.readString(okBody.remaining(), Charset.UTF8)
                            okBody.freeIfNeeded()
                            val okStatus = ok.status
                            ok.close()
                            // 2) without the token → auth filter short-circuits → 401, handler skipped.
                            val denied = request(Http3Request(method = "GET", authority = "localhost", path = "/denied"))
                            denied.readFullBody().freeIfNeeded()
                            val deniedStatus = denied.status
                            denied.close()
                            Triple(okStatus, okText, deniedStatus)
                        }
                    assertEquals(200, result.first, "authed request reached the handler")
                    assertEquals("ok:/ok", result.second)
                    assertEquals(401, result.third, "auth filter short-circuited the missing-token request")
                    // The AROUND filter ran for BOTH requests (even the short-circuited one, since it wraps
                    // the auth filter) — proving composition order outer→inner.
                    val seen =
                        setOf(
                            withTimeout(2.seconds.scaled) { observed.receive() },
                            withTimeout(2.seconds.scaled) { observed.receive() },
                        )
                    assertEquals(setOf("/ok", "/denied"), seen, "observe filter saw both requests")
                }
            }
        }

    // --- ALPN demux: HTTP/3 + a raw QUIC protocol sharing one listener on one UDP port ---

    /**
     * One listener offers `h3` AND a raw application protocol, routing each connection by its negotiated
     * ALPN: `h3` connections are served by the production [serveHttp3] path, `raw-echo` connections by a
     * plain QUIC stream echo. An HTTP/3 client and a raw QUIC client then both talk to the SAME port, and
     * each must reach its own stack — the end-to-end proof that two protocol stacks share one UDP listener.
     */
    @Test
    fun alpnDemux_http3AndRawProtocolShareOnePort() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val serverOptions =
                    QuicOptions.Default
                        .withPeerVerification(PeerVerification.Skipped)
                        .withIdleTimeout(IdleTimeout.After(10.seconds.scaled))
                        .forHttp3Server()

                withLoopbackQuicServer(
                    port = 0,
                    tlsConfig = testTlsConfig(),
                    quicOptions = serverOptions,
                    alpn = Alpn(ApplicationProtocol.H3, listOf(ApplicationProtocol("raw-echo"))),
                ) {
                    val serverJob =
                        launch {
                            connections {
                                when (handshake.applicationProtocol) {
                                    ApplicationProtocol.H3 ->
                                        serveHttp3(connectionOptions = connectionOptions) {
                                            val body = textBuffer("h3:${request.path}")
                                            try {
                                                response.send(200, body = body)
                                            } finally {
                                                body.freeIfNeeded()
                                            }
                                        }
                                    else ->
                                        handleStreams { incoming ->
                                            val (send, receive) = incoming as QuicStream
                                            val text = StringBuilder()
                                            receive.seam.readEach { text.append(it.readString(it.remaining(), Charset.UTF8)) }
                                            val out = textBuffer("raw:$text")
                                            try {
                                                send.seam.write(out, SendEnd.Finish)
                                            } finally {
                                                out.freeIfNeeded()
                                            }
                                        }
                                }
                            }
                        }
                    try {
                        // HTTP/3 client → the h3 route (production client + production serveHttp3).
                        val h3Result =
                            withHttp3Connection("localhost", port, clientQuicOptions, connectionOptions, 15.seconds.scaled) {
                                val response = request(Http3Request(method = "GET", authority = "localhost", path = "/shared"))
                                try {
                                    val body = response.readFullBody()
                                    val text = body.readString(body.remaining(), Charset.UTF8)
                                    body.freeIfNeeded()
                                    response.status to text
                                } finally {
                                    response.close()
                                }
                            }
                        assertEquals(200, h3Result.first)
                        assertEquals("h3:/shared", h3Result.second)

                        // Raw QUIC client → the raw-echo route on the SAME port.
                        val rawOptions =
                            QuicOptions.Default
                                .withPeerVerification(
                                    PeerVerification.Skipped,
                                ).withIdleTimeout(IdleTimeout.After(10.seconds.scaled))
                        val rawResult =
                            QuicConnection
                                .connect(
                                    "localhost",
                                    port,
                                    Alpn("raw-echo"),
                                    rawOptions,
                                    TransportConfig.Default.withConnectTimeout(15.seconds.scaled),
                                ) {
                                    val connection = this
                                    val echoed =
                                        connection
                                            .openStream { (send, receive) ->
                                                val ping = textBuffer("ping")
                                                try {
                                                    assertEquals(StreamWrite.Written, send.seam.write(ping, SendEnd.Finish))
                                                } finally {
                                                    ping.freeIfNeeded()
                                                }
                                                val text = StringBuilder()
                                                receive.seam.readEach { text.append(it.readString(it.remaining(), Charset.UTF8)) }
                                                text.toString()
                                            }.getOrElse { fail("no raw stream: $it") }
                                    echoed to connection.handshake.applicationProtocol
                                }.getOrElse { fail("raw QUIC client not connected: $it") }
                        assertEquals("raw:ping" to ApplicationProtocol("raw-echo"), rawResult)
                    } finally {
                        serverJob.cancel()
                    }
                }
            }
        }
}

/** A raw QUIC listener as [Http3LoopbackTestSuite]'s tests drive it: its port, and its connections to a handler. */
private class LoopbackQuicServer(
    private val listener: QuicListener,
    scope: CoroutineScope,
) : CoroutineScope by scope {
    val port: Int get() = listener.port

    /** Runs [handler] for every connection until the listener closes. */
    suspend fun connections(handler: suspend QuicConnection.() -> Unit) = listener.serve(handler)
}

/** Result holder for the production server-role test (the block returns GET + POST results). */
private data class ServerRoleResult(
    val getStatus: Int,
    val getBody: String,
    val getContentType: String?,
    val postStatus: Int,
    val postBody: String,
)

/** Result holder for the server-push test (its withHttp3Connection block returns several values). */
private data class PushResult(
    val mainBody: String,
    val promisedPath: String,
    val pushStatus: Int,
    val pushBody: String,
    val pushContentType: String?,
)

/**
 * HTTP/3 loopback test runner with a wall-clock timeout, mirroring `:quic`'s `runQuicTest`:
 * [runTest] gives the right per-platform [TestResult] shape (Unit on JVM/K-N), and the body runs on
 * [Dispatchers.Default] so real QUIC I/O and real timing work (no virtual-time fast-forward).
 *
 * On ANY failure it emits [Http3LoopbackDiagnostics.report] before rethrowing, so the failure carries
 * the step it reached and both ends' QUIC traces instead of a bare
 * a bare connection close. On host platforms that lands in the test XML's
 * `system-out`; on Android [Http3LoopbackTestSuite.emitDiagnostics] routes it to logcat instead.
 */
private fun Http3LoopbackTestSuite.runHttp3LoopbackTest(
    timeout: Duration = 30.seconds.scaled,
    block: suspend CoroutineScope.() -> Unit,
): TestResult =
    recordedTest(timeout = timeout + 15.seconds.scaled) {
        withContext(Dispatchers.Default) {
            try {
                withTimeout(timeout) { block() }
                // A body that passed can still be a failed test: a harness coroutine under a
                // SupervisorJob that died uncaught fails runTest at its END, after this try, with a
                // bare stack — the 2026-08-20 API-29 shape, where the report existed and was never
                // printed. The harness records those (Http3LoopbackDiagnostics.recordUncaught), so
                // fail HERE, through the report, before runTest's collector gets to.
                if (diagnostics.hasUncaught) {
                    throw AssertionError("the test body passed, but a harness coroutine died uncaught — see the report")
                }
            } catch (t: Throwable) {
                val report = diagnostics.report(t)
                // Emitted AND folded into the exception, because those two land in different places and
                // only one of them survives CI. emitDiagnostics writes to system-out (logcat on
                // Android), which reaches the test XML — but a CI job log shows the exception, and the
                // XML is clobbered outright by the JNI->FFM re-run. A WebTransport timeout on the Linux
                // lane was diagnosed from nothing but `TimeoutCancellationException at
                // JvmHttp3LoopbackTest.kt:34` for exactly this reason: the report existed and nobody
                // could see it. Same fix `withTracedQuicConnection` already applies in :testsuite.
                emitDiagnostics(report)
                // AssertionError, not the original: a TimeoutCancellationException IS a
                // CancellationException, and rethrowing one here lets the surrounding machinery treat a
                // real failure as an ordinary cancellation. At the outermost test boundary a
                // cancellation is a failure, so naming it as one costs nothing and keeps the report
                // attached to the thing CI prints. The original stays as the cause.
                throw AssertionError(report, t)
            }
        }
    }
