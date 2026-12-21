package com.ditchoom.http.h3

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.RequestBody
import com.ditchoom.http.h3.client.connectHttp3
import com.ditchoom.http.h3.client.forHttp3Server
import com.ditchoom.http.h3.server.bindHttp3
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.http.h3.webtransport.trySend
import com.ditchoom.io.retainAll
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.readEach
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.quic.tuning.FlowWindow
import com.ditchoom.sansio.Fields
import com.ditchoom.testkit.scaled
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * In-process HTTP/3 **loopback** suite: a real [connectHttp3] client talking to a minimal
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
 * "let the accept loop start" beat. It waited for nothing: `QuicListener.bind` (and `bindHttp3`,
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
abstract class Http3LoopbackTestSuite : Http3LoopbackHarness() {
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
                            connectHttp3(
                                "localhost",
                                port,
                                quicOptions = clientQuicOptions,
                                connectionOptions = connectionOptions,
                                timeout = 15.seconds.scaled,
                            ) {
                                val response =
                                    request(
                                        Http3Request(
                                            method = Method.Get,
                                            authority = Authority("localhost"),
                                            path = RequestTarget("/hello"),
                                        ),
                                    )
                                try {
                                    val body =
                                        response.body
                                            .retainAll(
                                                64.MiB,
                                            ).orReturn { throw AssertionError("body: $it") }
                                            .use { it.contiguous() }
                                    val text = body.readText(body.remaining())
                                    body.freeIfNeeded()
                                    Triple(response.status.code, response.headers.text("content-type"), text)
                                } finally {
                                    response.close()
                                }
                            }
                        assertEquals(200, result.first)
                        assertEquals("hello from h3 loopback", result.third)
                        assertEquals("text/plain", result.second)
                    } finally {
                        serverJob.cancel()
                    }
                }
            }
        }

    /**
     * Closing our own connection is not the server closing its control stream. Leaving the
     * [connectHttp3] block closes the QUIC connection with the router still parked on the server's
     * control and QPACK streams; those reads end with the connection's close, and the connection must
     * record no HTTP/3 violation for it.
     */
    @Test
    fun aLocalCloseRecordsNoCriticalStreamViolation() =
        runHttp3LoopbackTest {
            wrapTestBody {
                bindHttp3(
                    port = 0,
                    tlsConfig = testTlsConfig(),
                    quicOptions = serverQuicOptions,
                    connectionOptions = connectionOptions,
                    qpackCapacity = 4096,
                    onRequest = { response.send(Status(200)) },
                ) {
                    val connection =
                        connectHttp3(
                            "localhost",
                            port.number,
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
                            connectHttp3(
                                "localhost",
                                port,
                                quicOptions = clientQuicOptions,
                                connectionOptions = connectionOptions,
                                timeout = 15.seconds.scaled,
                            ) {
                                val payload = "ping-body"
                                val bodyBuf = BufferFactory.deterministic().allocate(payload.length.bytes)
                                bodyBuf.writeText(payload, Utf8.Strict)
                                bodyBuf.resetForRead()
                                try {
                                    val response =
                                        request(
                                            Http3Request(
                                                method = Method.Post,
                                                authority = Authority("localhost"),
                                                path = RequestTarget("/echo"),
                                                body = RequestBody.Bytes(bodyBuf),
                                            ),
                                        )
                                    try {
                                        val body =
                                            response.body
                                                .retainAll(64.MiB)
                                                .orReturn { throw AssertionError("body: $it") }
                                                .use { it.contiguous() }
                                        val out = body.readText(body.remaining())
                                        body.freeIfNeeded()
                                        response.status.code to out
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
                            connectHttp3(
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
                                        request(
                                            Http3Request(
                                                method = Method.Get,
                                                authority = Authority("localhost"),
                                                path = RequestTarget("/"),
                                            ),
                                        )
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
                        connectHttp3(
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
                                    request(
                                        Http3Request(method = Method.Get, authority = Authority("localhost"), path = RequestTarget("/")),
                                    )
                                }
                            assertEquals(Http3ErrorCode.FRAME_UNEXPECTED, first.errorCode)
                            val recorded = connectionError ?: fail("the violation must have aborted the connection: $first")
                            diagnostics.mark("connection aborted with ${recorded.violation}; issuing a second request")
                            val second =
                                assertFailsWith<Http3StreamException>(
                                    "a request on a connection this endpoint aborted must fail with the recorded " +
                                        "violation, not with the transport's close (#537)",
                                ) {
                                    request(
                                        Http3Request(
                                            method = Method.Get,
                                            authority = Authority("localhost"),
                                            path = RequestTarget("/again"),
                                        ),
                                    )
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
                            connectHttp3(
                                "localhost",
                                port,
                                // Only the receive window is narrowed, and only for this test: it is what
                                // makes the server's write block, and it is a client-side limit so the
                                // server needs no special configuration to be caught mid-response.
                                quicOptions =
                                    clientQuicOptions.withFlowControl(
                                        FlowControl.Default
                                            .withInitialMaxData(windowBytes.bytes)
                                            .withInitialMaxStreamDataBidiLocal(windowBytes.bytes)
                                            .withInitialMaxStreamDataBidiRemote(windowBytes.bytes)
                                            // Pinned, not left null: quiche auto-tunes a stream's
                                            // window upward as the receiver consumes, and a window
                                            // that grew past the body would let the server finish
                                            // and put the race back.
                                            .withMaxConnectionWindow((FlowWindow.of(windowBytes.bytes) as FlowWindow.Made.Ok).window)
                                            .withMaxStreamWindow((FlowWindow.of(windowBytes.bytes) as FlowWindow.Made.Ok).window),
                                    ),
                                connectionOptions = connectionOptions,
                                timeout = 15.seconds.scaled,
                            ) {
                                val e =
                                    assertFailsWith<Http3StreamException> {
                                        request(
                                            Http3Request(
                                                method = Method.Get,
                                                authority = Authority("localhost"),
                                                path = RequestTarget("/"),
                                            ),
                                        )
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
                            connectHttp3(
                                "localhost",
                                port,
                                quicOptions = clientQuicOptions,
                                connectionOptions = connectionOptions,
                                timeout = 15.seconds.scaled,
                            ) {
                                val bad =
                                    assertFailsWith<Http3StreamException> {
                                        request(
                                            Http3Request(
                                                method = Method.Get,
                                                authority = Authority("localhost"),
                                                path = RequestTarget("/bad"),
                                            ),
                                        )
                                    }
                                // A stream-scoped reset must NOT have aborted the whole connection.
                                assertNull(connectionError, "malformed message must reset the stream, not close the connection")
                                val response =
                                    request(
                                        Http3Request(
                                            method = Method.Get,
                                            authority = Authority("localhost"),
                                            path = RequestTarget("/good"),
                                        ),
                                    )
                                try {
                                    val body =
                                        response.body
                                            .retainAll(
                                                64.MiB,
                                            ).orReturn { throw AssertionError("body: $it") }
                                            .use { it.contiguous() }
                                    val text = body.readText(body.remaining())
                                    body.freeIfNeeded()
                                    Triple(bad.errorCode, response.status.code, text)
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
                        connectHttp3(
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
                                            method = Method.Get,
                                            authority = Authority("localhost"),
                                            path = RequestTarget("/item-$i"),
                                            headers = fieldsOf("x-client" to "client-token"),
                                        ),
                                    )
                                try {
                                    val body =
                                        response.body
                                            .retainAll(
                                                64.MiB,
                                            ).orReturn { throw AssertionError("body: $it") }
                                            .use { it.contiguous() }
                                    val text = body.readText(body.remaining())
                                    body.freeIfNeeded()
                                    assertEquals(200, response.status.code, "request $i status")
                                    assertEquals(
                                        "server-token",
                                        response.headers.text("x-server"),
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
                            connectHttp3(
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
                                val response =
                                    request(
                                        Http3Request(
                                            method = Method.Get,
                                            authority = Authority("localhost"),
                                            path = RequestTarget("/index.html"),
                                        ),
                                    )
                                val mainBody =
                                    response.body
                                        .retainAll(
                                            64.MiB,
                                        ).orReturn { throw AssertionError("body: $it") }
                                        .use { it.contiguous() }
                                val mainText = mainBody.readText(mainBody.remaining())
                                mainBody.freeIfNeeded()
                                response.close()

                                val push = pushDeferred.await()
                                val pushResponse = withTimeout(10.seconds.scaled) { push.response() }
                                val pushBody =
                                    pushResponse.body
                                        .retainAll(64.MiB)
                                        .orReturn { throw AssertionError("body: $it") }
                                        .use { it.contiguous() }
                                val pushText = pushBody.readText(pushBody.remaining())
                                pushBody.freeIfNeeded()
                                val contentType = pushResponse.headers.text("content-type")
                                pushResponse.close()
                                assertNull(connectionError, "server push must not raise a connection error")
                                PushResult(mainText, push.promisedRequest.path.text, pushResponse.status.code, pushText, contentType)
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
                // The PRODUCTION server (bindHttp3) initiates a push: for GET /index.html its
                // handler calls exchange.push("/style.css") { … }, sending a PUSH_PROMISE on the request
                // stream + a push stream. The real client (push enabled) receives it on `pushes`.
                bindHttp3(
                    port = 0,
                    tlsConfig = testTlsConfig(),
                    quicOptions = serverQuicOptions,
                    connectionOptions = connectionOptions,
                    onRequest = {
                        if (request.path.text == "/index.html") {
                            push(path = RequestTarget("/style.css")) {
                                val css = textBuffer("body{color:green}")
                                try {
                                    send(Status(200), fieldsOf("content-type" to "text/css"), css)
                                } finally {
                                    css.freeIfNeeded()
                                }
                            }
                        }
                        val html = textBuffer("<html>")
                        try {
                            response.send(Status(200), Fields.Empty, html)
                        } finally {
                            html.freeIfNeeded()
                        }
                    },
                ) {
                    val result =
                        connectHttp3(
                            "localhost",
                            port.number,
                            quicOptions = clientQuicOptions,
                            connectionOptions = connectionOptions,
                            timeout = 15.seconds.scaled,
                            maxPushId = 8,
                        ) {
                            // Let our MAX_PUSH_ID reach the server before it handles the request.
                            withTimeout(5.seconds.scaled) { peerSettings() }
                            settleClientControlStream()
                            val pushDeferred = async { withTimeout(10.seconds.scaled) { pushes.first() } }
                            val r =
                                request(
                                    Http3Request(
                                        method = Method.Get,
                                        authority = Authority("localhost"),
                                        path = RequestTarget("/index.html"),
                                    ),
                                )
                            val htmlBody =
                                r.body
                                    .retainAll(64.MiB)
                                    .orReturn { throw AssertionError("body: $it") }
                                    .use { it.contiguous() }
                            val htmlText = htmlBody.readText(htmlBody.remaining())
                            htmlBody.freeIfNeeded()
                            r.close()

                            val push = pushDeferred.await()
                            val pushResponse = withTimeout(10.seconds.scaled) { push.response() }
                            val pb =
                                pushResponse.body
                                    .retainAll(
                                        64.MiB,
                                    ).orReturn { throw AssertionError("body: $it") }
                                    .use { it.contiguous() }
                            val pText = pb.readText(pb.remaining())
                            pb.freeIfNeeded()
                            val ct = pushResponse.headers.text("content-type")
                            pushResponse.close()
                            assertNull(connectionError, "server-initiated push must not raise a connection error")
                            PushResult(htmlText, push.promisedRequest.path.text, pushResponse.status.code, pText, ct)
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
                bindHttp3(
                    port = 0,
                    tlsConfig = testTlsConfig(),
                    quicOptions = serverQuicOptions,
                    connectionOptions = connectionOptions,
                    onRequest = {
                        if (request.path.text == "/index.html") {
                            repeat(3) { i ->
                                push(path = RequestTarget("/asset-$i.css")) {
                                    val b = textBuffer("asset-$i")
                                    try {
                                        send(Status(200), Fields.Empty, b)
                                    } finally {
                                        b.freeIfNeeded()
                                    }
                                }
                            }
                        }
                        val html = textBuffer("<html>")
                        try {
                            response.send(Status(200), Fields.Empty, html)
                        } finally {
                            html.freeIfNeeded()
                        }
                    },
                ) {
                    val paths =
                        connectHttp3(
                            "localhost",
                            port.number,
                            quicOptions = clientQuicOptions,
                            connectionOptions = connectionOptions,
                            timeout = 15.seconds.scaled,
                            maxPushId = 8,
                        ) {
                            withTimeout(5.seconds.scaled) { peerSettings() }
                            settleClientControlStream()
                            val collected = async { withTimeout(10.seconds.scaled) { pushes.take(3).toList() } }
                            val r =
                                request(
                                    Http3Request(
                                        method = Method.Get,
                                        authority = Authority("localhost"),
                                        path = RequestTarget("/index.html"),
                                    ),
                                )
                            r.body
                                .retainAll(64.MiB)
                                .orReturn { throw AssertionError("body: $it") }
                                .use { it.contiguous() }
                                .freeIfNeeded()
                            r.close()
                            val received = collected.await()
                            received.forEach { p ->
                                val pr = withTimeout(10.seconds.scaled) { p.response() }
                                pr.body
                                    .retainAll(64.MiB)
                                    .orReturn { throw AssertionError("body: $it") }
                                    .use { it.contiguous() }
                                    .freeIfNeeded()
                                pr.close()
                            }
                            received.map { it.promisedRequest.path.text }.sorted()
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
                            connectHttp3(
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
                                    val r =
                                        request(
                                            Http3Request(
                                                method = Method.Get,
                                                authority = Authority("localhost"),
                                                path = RequestTarget("/p$i"),
                                            ),
                                        )
                                    r.body
                                        .retainAll(64.MiB)
                                        .orReturn { throw AssertionError("body: $it") }
                                        .use { it.contiguous() }
                                        .freeIfNeeded()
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
                // The PRODUCTION server role (`bindHttp3` + Http3ServerConnection) answering a real
                // `connectHttp3` client: GET returns headers+body, POST echoes the request body via
                // the streaming Http3ServerRequest.body.readAll / Http3ServerResponse.send path.
                bindHttp3(
                    port = 0,
                    tlsConfig = testTlsConfig(),
                    quicOptions = serverQuicOptions,
                    connectionOptions = connectionOptions,
                    onRequest = {
                        when (request.method.token) {
                            "GET" -> {
                                val body = textBuffer("hi from the h3 server")
                                try {
                                    response.send(Status(200), fieldsOf("content-type" to "text/plain"), body)
                                } finally {
                                    body.freeIfNeeded()
                                }
                            }
                            "POST" -> {
                                val reqBody =
                                    request.body
                                        .retainAll(
                                            64.MiB,
                                        ).orReturn { throw AssertionError("body: $it") }
                                        .use { it.contiguous() }
                                val echo = "echo:" + reqBody.readText(reqBody.remaining())
                                reqBody.freeIfNeeded()
                                val out = textBuffer(echo)
                                try {
                                    response.send(Status(201), Fields.Empty, out)
                                } finally {
                                    out.freeIfNeeded()
                                }
                            }
                            else -> response.send(Status(404))
                        }
                    },
                ) {
                    val result =
                        connectHttp3("localhost", port.number, clientQuicOptions, connectionOptions, 15.seconds.scaled) {
                            val g =
                                request(Http3Request(method = Method.Get, authority = Authority("localhost"), path = RequestTarget("/hi")))
                            val gBody =
                                g.body
                                    .retainAll(64.MiB)
                                    .orReturn { throw AssertionError("body: $it") }
                                    .use { it.contiguous() }
                            val gText = gBody.readText(gBody.remaining())
                            gBody.freeIfNeeded()
                            val gOut = Triple(g.status.code, gText, g.headers.text("content-type"))
                            g.close()

                            val reqBuf = textBuffer("server-echo-me")
                            val p =
                                try {
                                    request(
                                        Http3Request(
                                            method = Method.Post,
                                            authority = Authority("localhost"),
                                            path = RequestTarget("/echo"),
                                            body = RequestBody.Bytes(reqBuf),
                                        ),
                                    )
                                } finally {
                                    reqBuf.freeIfNeeded()
                                }
                            val pBody =
                                p.body
                                    .retainAll(64.MiB)
                                    .orReturn { throw AssertionError("body: $it") }
                                    .use { it.contiguous() }
                            val pText = pBody.readText(pBody.remaining())
                            pBody.freeIfNeeded()
                            val pStatus = p.status.code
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
                bindHttp3(
                    port = 0,
                    tlsConfig = testTlsConfig(),
                    quicOptions = serverQuicOptions,
                    connectionOptions = connectionOptions,
                    qpackCapacity = 4096,
                    onRequest = {
                        val echoed = request.headers.text("x-client")
                        val out = textBuffer("echo:$echoed")
                        try {
                            response.send(Status(200), fieldsOf("x-server" to "server-token"), out)
                        } finally {
                            out.freeIfNeeded()
                        }
                    },
                ) {
                    diagnostics.mark("server up; dialing")
                    connectHttp3("localhost", port.number, clientQuicOptions, connectionOptions, 15.seconds.scaled) {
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
                                        method = Method.Get,
                                        authority = Authority("localhost"),
                                        path = RequestTarget("/item-$i"),
                                        headers = fieldsOf("x-client" to "client-token"),
                                    ),
                                )
                            try {
                                diagnostics.mark("request $i: reading body")
                                val body =
                                    response.body
                                        .retainAll(
                                            64.MiB,
                                        ).orReturn { throw AssertionError("body: $it") }
                                        .use { it.contiguous() }
                                val text = body.readText(body.remaining())
                                body.freeIfNeeded()
                                assertEquals(200, response.status.code, "request $i status")
                                assertEquals(
                                    "server-token",
                                    response.headers.text("x-server"),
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
                            connectHttp3(
                                "localhost",
                                port,
                                quicOptions = clientQuicOptions,
                                connectionOptions = connectionOptions,
                                timeout = 15.seconds.scaled,
                            ) {
                                withTimeout(5.seconds.scaled) { peerSettings() }
                            }
                        // Our server advertises a static-table-only QPACK config (capacity 0).
                        assertEquals(ByteCount.ZERO, settings.qpackMaxTableCapacity)
                        assertEquals(0L, settings.qpackBlockedStreams)
                    } finally {
                        serverJob.cancel()
                    }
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
                        observed.trySend(request.path.text)
                        next(this)
                    }
                }
                val requireToken: Http3RequestFilter = { next ->
                    {
                        if (request.headers.text("x-token") != null) {
                            next(this)
                        } else {
                            response.send(Status(401)) // short-circuit: inner handler never runs
                        }
                    }
                }
                val handler: Http3RequestHandler = {
                    val body = textBuffer("ok:${request.path.text}")
                    try {
                        response.send(Status(200), Fields.Empty, body)
                    } finally {
                        body.freeIfNeeded()
                    }
                }

                bindHttp3(
                    port = 0,
                    tlsConfig = testTlsConfig(),
                    quicOptions = serverQuicOptions,
                    connectionOptions = connectionOptions,
                    onRequest = observe.then(requireToken).then(handler),
                ) {
                    val result =
                        connectHttp3("localhost", port.number, clientQuicOptions, connectionOptions, 15.seconds.scaled) {
                            // 1) with the token → passes both filters → handler → 200 + body.
                            val ok =
                                request(
                                    Http3Request(
                                        method = Method.Get,
                                        authority = Authority("localhost"),
                                        path = RequestTarget("/ok"),
                                        headers = fieldsOf("x-token" to "secret"),
                                    ),
                                )
                            val okBody =
                                ok.body
                                    .retainAll(64.MiB)
                                    .orReturn { throw AssertionError("body: $it") }
                                    .use { it.contiguous() }
                            val okText = okBody.readText(okBody.remaining())
                            okBody.freeIfNeeded()
                            val okStatus = ok.status.code
                            ok.close()
                            // 2) without the token → auth filter short-circuits → 401, handler skipped.
                            val denied =
                                request(
                                    Http3Request(method = Method.Get, authority = Authority("localhost"), path = RequestTarget("/denied")),
                                )
                            denied.body
                                .retainAll(64.MiB)
                                .orReturn { throw AssertionError("body: $it") }
                                .use { it.contiguous() }
                                .freeIfNeeded()
                            val deniedStatus = denied.status.code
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
                        .withIdleTimeout((IdleTimeout.After.of(10.seconds.scaled) as IdleTimeout.After.Made.Ok).timeout)
                        .forHttp3Server()

                withLoopbackQuicServer(
                    port = 0,
                    tlsConfig = testTlsConfig(),
                    quicOptions = serverOptions,
                    alpn = Alpn(Http3Alpn, listOf(ApplicationProtocol("raw-echo"))),
                ) {
                    val serverJob =
                        launch {
                            connections {
                                when (handshake.applicationProtocol) {
                                    Http3Alpn ->
                                        serveHttp3(connectionOptions = connectionOptions) {
                                            val body = textBuffer("h3:${request.path.text}")
                                            try {
                                                response.send(Status(200), Fields.Empty, body)
                                            } finally {
                                                body.freeIfNeeded()
                                            }
                                        }
                                    else ->
                                        handleStreams {
                                            val (send, receive) = this as QuicStream
                                            val text = StringBuilder()
                                            receive.seam.readEach { text.append(it.readText(it.remaining())) }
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
                            connectHttp3("localhost", port, clientQuicOptions, connectionOptions, 15.seconds.scaled) {
                                val response =
                                    request(
                                        Http3Request(
                                            method = Method.Get,
                                            authority = Authority("localhost"),
                                            path = RequestTarget("/shared"),
                                        ),
                                    )
                                try {
                                    val body =
                                        response.body
                                            .retainAll(
                                                64.MiB,
                                            ).orReturn { throw AssertionError("body: $it") }
                                            .use { it.contiguous() }
                                    val text = body.readText(body.remaining())
                                    body.freeIfNeeded()
                                    response.status.code to text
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
                                ).withIdleTimeout((IdleTimeout.After.of(10.seconds.scaled) as IdleTimeout.After.Made.Ok).timeout)
                        val rawResult =
                            connectQuic(
                                Quiche,
                                Dial("localhost", port),
                                Alpn("raw-echo"),
                                rawOptions,
                                TransportConfig.Default.withConnectTimeout(15.seconds.scaled),
                            ) {
                                val connection = this
                                val echoed =
                                    connection
                                        .openStream {
                                            val ping = textBuffer("ping")
                                            try {
                                                assertEquals(StreamWrite.Written, send.seam.write(ping, SendEnd.Finish))
                                            } finally {
                                                ping.freeIfNeeded()
                                            }
                                            val text = StringBuilder()
                                            receive.seam.readEach { text.append(it.readText(it.remaining())) }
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

/** Result holder for the production server-role test (the block returns GET + POST results). */
private data class ServerRoleResult(
    val getStatus: Int,
    val getBody: String,
    val getContentType: String?,
    val postStatus: Int,
    val postBody: String,
)

/** Result holder for the server-push test (its connectHttp3 block returns several values). */
private data class PushResult(
    val mainBody: String,
    val promisedPath: String,
    val pushStatus: Int,
    val pushBody: String,
    val pushContentType: String?,
)
