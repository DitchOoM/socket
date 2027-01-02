@file:OptIn(
    com.ditchoom.buffer.InternalBufferApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.io.ExperimentalIoApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
)

package com.ditchoom.http.h3

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.forHttp3Server
import com.ditchoom.http.h3.server.H3ServerSettings
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.http.h3.webtransport.Http3WebTransportSession
import com.ditchoom.http.h3.webtransport.SessionState
import com.ditchoom.http.h3.webtransport.WebTransportLimits
import com.ditchoom.http.h3.webtransport.WebTransportRequest
import com.ditchoom.http.h3.webtransport.WebTransportTransport
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.http.h3.webtransport.withSession
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.receive
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.retainAll
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.readEach
import com.ditchoom.sansio.Fields
import com.ditchoom.testkit.scaled
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.webtransport.SessionNotOpened
import com.ditchoom.webtransport.WebTransportAnswer
import com.ditchoom.webtransport.WebTransportAppErrorCode
import com.ditchoom.webtransport.WebTransportCloseText
import com.ditchoom.webtransport.WebTransportOffer
import com.ditchoom.webtransport.WebTransportProtocol
import com.ditchoom.webtransport.WebTransportReceiveStream
import com.ditchoom.webtransport.WebTransportSendStream
import com.ditchoom.webtransport.WebTransportSession
import com.ditchoom.webtransport.WebTransportStream
import com.ditchoom.webtransport.end
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.concurrent.atomics.AtomicInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * WebTransport over HTTP/3 on a real QUIC connection: a [com.ditchoom.http.h3.client.connectHttp3] client opening
 * sessions on a [com.ditchoom.http.h3.server.bindHttp3] that answers each Extended CONNECT through its
 * `onWebTransport` handler. Both ends are the production entry points, so the wiring (SETTINGS, QUIC options, the
 * CONNECT's answer, streams and datagrams) is proved end to end, on each platform that subclasses this.
 */
abstract class Http3WebTransportLoopbackTestSuite : Http3LoopbackHarness() {
    private val on = WebTransportUse.On(WebTransportLimits.Default.withSessions(4u))
    private val request = WebTransportRequest(authority = Authority("localhost"), path = "/wt")

    /** Serves [onWebTransport] with WebTransport as [serverUse] says and runs [client] against it; [afterClient] runs beside the server. */
    private suspend fun <R> viaWebTransport(
        serverUse: WebTransportUse = on,
        clientUse: WebTransportUse = on,
        onWebTransport: suspend (WebTransportOffer) -> Unit,
        afterClient: suspend (R) -> Unit = {},
        client: suspend Http3Connection.() -> R,
    ): R =
        bindHttp3(
            port = 0,
            tlsConfig = testTlsConfig(),
            quicOptions = serverQuicOptions,
            connectionOptions = connectionOptions,
            webTransport = serverUse,
            onWebTransport = onWebTransport,
            onRequest = { respond(h3Head(Status(404))) },
        ) {
            val result =
                connectHttp3(
                    "localhost",
                    port.number,
                    clientQuicOptions,
                    connectionOptions,
                    15.seconds.scaled,
                    webTransport = clientUse,
                    block = client,
                )
            afterClient(result)
            result
        }

    private fun <T> Outcome<T, Failure>.session(): T = fold({ it }, { fail("no session: $it") })

    /** Why no session was made. */
    private fun Outcome<*, *>.why(): SessionNotOpened = assertIs<SessionNotOpened>(fold({ fail("a session was made") }, { it }))

    private suspend fun WebTransportSendStream.writeText(text: String) {
        val buffer = textBuffer(text)
        try {
            write(buffer).fold({ }, { fail("not sent: $it") })
        } finally {
            buffer.freeIfNeeded()
        }
    }

    /** Writes [text] and finishes. */
    private suspend fun WebTransportSendStream.writeLast(text: String) {
        writeText(text)
        closeWrite().fold({ }, { fail("not finished: $it") })
    }

    /** What a stream's receiving side gave: its text, and why it gave no more. */
    private class ReadText(
        val text: String,
        val end: End,
    )

    private suspend fun WebTransportReceiveStream.readText(): ReadText {
        val text = StringBuilder()
        return ReadText(text.toString(), readEach { text.append(readString()) }).let { ReadText(text.toString(), it.end) }
    }

    /** Runs [block] on the first of [each]'s streams and answers its value; the session stays open. */
    private suspend fun <S, T> onFirst(
        each: suspend (suspend (S) -> Unit) -> End,
        block: suspend (S) -> T,
    ): T =
        coroutineScope {
            val first = CompletableDeferred<T>()
            val accepting = launch { each { first.complete(block(it)) } }
            try {
                withTimeout(5.seconds.scaled) { first.await() }
            } finally {
                accepting.cancel()
            }
        }

    /** Reads the first stream's text, answers `echo:` and it back, and finishes. */
    private suspend fun WebTransportSession.echoFirstStream() =
        onFirst(::acceptEach) {
            it.send.writeLast("echo:${it.receive.readText().text}")
        }

    private suspend fun WebTransportSession.openedStream(): WebTransportStream = open().getOrElse { fail("no stream opened") }

    private suspend fun WebTransportSession.openedSend(): WebTransportSendStream = openUni().getOrElse { fail("no stream opened") }

    private suspend fun ended(session: CompletableDeferred<End>): End = withTimeout(5.seconds.scaled) { session.await() }

    private suspend fun WebTransportSession.received(): String =
        when (val got = datagrams.receive { it.payload.readString() }) {
            is DatagramReceipt.Received -> got.value
            is DatagramReceipt.Closed -> fail("no datagram: $got")
        }

    private fun WebTransportSession.sendDatagram(text: String) {
        val payload = textBuffer(text)
        try {
            assertEquals(DatagramSend.Sent, datagrams.send(payload))
        } finally {
            payload.freeIfNeeded()
        }
    }

    private fun assertPeerClosed(
        code: Long,
        reason: String,
        end: End,
    ) {
        val closed = assertIs<End.PeerClosed>(end)
        assertEquals<EndCode>(RawCode(code), closed.code)
        assertEquals(PeerReason.of(reason).toString(), closed.reason.toString())
    }

    // --- Establishing a session ---

    @Test
    fun webTransport_establishSession_happyPath() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val serverSaw = CompletableDeferred<Triple<String, String, Long>>()
                viaWebTransport(
                    onWebTransport = { offer ->
                        offer.accept {
                            serverSaw.complete(Triple(offer.authority.text, offer.path, (this as Http3WebTransportSession).core.id.id))
                            awaitEnd()
                        }
                    },
                ) {
                    val (protocol, id) = withSession(request) { protocol to core.id.id }.session()
                    assertEquals(WebTransportProtocol.None, protocol)
                    val (authority, path, serverId) = withTimeout(5.seconds.scaled) { serverSaw.await() }
                    assertEquals("localhost", authority)
                    assertEquals("/wt", path)
                    assertEquals(id, serverId, "the CONNECT stream's id is the session id on both ends")
                }
            }
        }

    @Test
    fun webTransport_serverRejects_typedConnectRejected() =
        runHttp3LoopbackTest {
            wrapTestBody {
                for (status in listOf(401, 403, 404)) {
                    viaWebTransport(onWebTransport = { assertEquals(Outcome.Ok, it.refuse(Status(status))) }) {
                        // Identical input answers an equal typed failure, every time, on the same connection.
                        repeat(2) {
                            val answer = withSession(request) { fail("a rejected CONNECT runs no block") }
                            assertEquals<SessionNotOpened>(SessionNotOpened.Refused(Status(status)), answer.why())
                        }
                    }
                }
            }
        }

    @Test
    fun webTransport_handlerThatReturnsWithoutAnswering_rejects404() =
        runHttp3LoopbackTest {
            wrapTestBody {
                viaWebTransport(onWebTransport = { }) {
                    assertEquals<SessionNotOpened>(SessionNotOpened.Refused(Status(404)), withSession(request) { }.why())
                }
            }
        }

    @Test
    fun webTransport_peerWithoutSupport_isRefusedBeforeAnythingIsSent() =
        runHttp3LoopbackTest {
            wrapTestBody {
                // The server runs plain HTTP/3: no WebTransport setting, no datagrams.
                viaWebTransport(serverUse = WebTransportUse.Off, onWebTransport = { fail("the server advertises no WebTransport") }) {
                    val lacks = assertIs<SessionNotOpened.CannotWebTransport.PeerDoesNotSupport>(withSession(request) { }.why())
                    assertEquals(
                        setOf("ExtendedConnect", "HttpDatagrams", "WebTransportSetting"),
                        lacks.missing
                            .textOr("")
                            .split(", ")
                            .toSet(),
                    )
                    // Nothing was sent: the connection serves its next request as if it had never been asked.
                    val response =
                        request(Http3Request(method = Method.Get, authority = Authority("localhost"), path = RequestTarget("/after")))
                    try {
                        assertEquals(404, response.status.code)
                    } finally {
                        response.close()
                    }
                }
            }
        }

    @Test
    fun webTransport_notEnabledLocally_typedRefusal() =
        runHttp3LoopbackTest {
            wrapTestBody {
                viaWebTransport(clientUse = WebTransportUse.Off, onWebTransport = { fail("a client that is off sends no CONNECT") }) {
                    assertSame(SessionNotOpened.BadSetup.NotEnabledLocally, withSession(request) { }.why())
                }
            }
        }

    @Test
    fun webTransport_twoConcurrentSessions_getDistinctIds() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val serverIds = Channel<Long>(Channel.UNLIMITED)
                viaWebTransport(
                    onWebTransport = { offer ->
                        offer.accept {
                            serverIds.trySend((this as Http3WebTransportSession).core.id.id)
                            awaitEnd()
                        }
                    },
                ) {
                    val (a, b) =
                        withSession(WebTransportRequest(Authority("localhost"), "/a")) {
                            val first = core.id.id
                            withSession(WebTransportRequest(Authority("localhost"), "/b")) {
                                first to core.id.id
                            }.session()
                        }.session()
                    assertNotEquals(a, b, "two sessions on one connection have distinct ids")
                    val seen = withTimeout(5.seconds.scaled) { setOf(serverIds.receive(), serverIds.receive()) }
                    assertEquals(setOf(a, b), seen)
                }
            }
        }

    @Test
    fun webTransport_sessionLimit_refusesTheNextSessionTyped() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val one = WebTransportUse.On(WebTransportLimits.Default.withSessions(1u))
                viaWebTransport(clientUse = one, onWebTransport = { offer -> offer.accept { awaitEnd() } }) {
                    withSession(request) {
                        assertEquals<SessionNotOpened>(
                            SessionNotOpened.CannotWebTransport.SessionLimitReached(1u),
                            withSession(request) { }.why(),
                        )
                    }.session()
                }
            }
        }

    @Test
    fun webTransport_protocol_isOfferedAndTheServersChoiceIsKnown() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val offered = CompletableDeferred<List<String>>()
                viaWebTransport(
                    onWebTransport = { offer ->
                        offered.complete(offer.offeredProtocols)
                        offer.accept(WebTransportAnswer.Default.withProtocol("b")) { awaitEnd() }
                    },
                ) {
                    val chosen =
                        withSession(
                            WebTransportRequest(Authority("localhost"), "/wt", protocols = listOf("a", "b")),
                        ) { protocol }.session()
                    assertEquals<WebTransportProtocol>(WebTransportProtocol.Chosen("b"), chosen)
                    assertEquals(listOf("a", "b"), withTimeout(5.seconds.scaled) { offered.await() })
                }
            }
        }

    // --- Streams ---

    @Test
    fun webTransport_clientOpensBidiStream_serverEchoes() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val reply =
                    viaWebTransport(
                        onWebTransport = { offer ->
                            offer.accept {
                                this.echoFirstStream()
                                awaitEnd()
                            }
                        },
                    ) {
                        withSession(request) {
                            val stream = this.openedStream()
                            stream.send.writeLast("hello")
                            withTimeout(5.seconds.scaled) { stream.receive.readText() }
                        }.session()
                    }
                assertEquals("echo:hello", reply.text)
                assertSame(End.PeerFinished, reply.end)
            }
        }

    @Test
    fun webTransport_clientOpensUniStream_serverReceives() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val serverGot = CompletableDeferred<String>()
                viaWebTransport(
                    onWebTransport = { offer ->
                        offer.accept {
                            serverGot.complete(onFirst(::acceptUniEach) { it.readText().text })
                            awaitEnd()
                        }
                    },
                ) {
                    withSession(request) {
                        openedSend().writeLast("uni-payload")
                        // Held until the server has read it: leaving the block ends the session and its streams.
                        assertEquals("uni-payload", withTimeout(5.seconds.scaled) { serverGot.await() })
                    }.session()
                }
            }
        }

    @Test
    fun webTransport_serverOpensUniStream_clientReceives() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val got =
                    viaWebTransport(
                        onWebTransport = { offer ->
                            offer.accept {
                                openedSend().writeLast("from-server")
                                awaitEnd()
                            }
                        },
                    ) {
                        withSession(request) {
                            onFirst(::acceptUniEach) { it.readText().text }
                        }.session()
                    }
                assertEquals("from-server", got)
            }
        }

    @Test
    fun webTransport_streamReset_codeRoundTripsThroughHttp3Space() =
        runHttp3LoopbackTest {
            wrapTestBody {
                // A code that straddles a skip boundary of the HTTP/3 code space, so a pass-through would not round-trip.
                val wtCode = WebTransportAppErrorCode(0x1e7u)
                val observed =
                    viaWebTransport(
                        onWebTransport = { offer ->
                            offer.accept {
                                onFirst(::acceptEach) { stream ->
                                    withTimeout(5.seconds.scaled) { stream.receive.read { remaining } }.fold({ }, { fail("no bytes: $it") })
                                    stream.receive.stop(wtCode)
                                    stream.send.reset(wtCode)
                                }
                                awaitEnd()
                            }
                        },
                    ) {
                        withSession(request) {
                            val stream = this.openedStream()
                            stream.send.writeText("hello")
                            // Keep writing until the peer's STOP_SENDING surfaces, decoded back to the application's code.
                            val stopped =
                                withTimeout(5.seconds.scaled) {
                                    while (true) {
                                        stream.send.write(textBuffer("x")).fold({ }, { return@withTimeout it })
                                        delay(25)
                                    }
                                    @Suppress("UNREACHABLE_CODE")
                                    error("unreachable")
                                }
                            val reset = withTimeout(5.seconds.scaled) { stream.receive.readText() }
                            stopped to reset.end
                        }.session()
                    }
                for (end in listOf(observed.first, observed.second)) assertEquals(wtCode.end, assertIs<End.PeerReset>(end).code)
            }
        }

    // --- Datagrams ---

    @Test
    fun webTransport_datagramRoundTrip() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val reply =
                    viaWebTransport(
                        onWebTransport = { offer ->
                            offer.accept {
                                sendDatagram("pong:${received()}")
                                awaitEnd()
                            }
                        },
                    ) {
                        withSession(request) {
                            sendDatagram("ping")
                            withTimeout(5.seconds.scaled) { received() }
                        }.session()
                    }
                assertEquals("pong:ping", reply)
            }
        }

    // --- Closing and draining ---

    @Test
    fun webTransport_clientCloses_serverObservesCodeAndReason() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val serverEnd = CompletableDeferred<End>()
                viaWebTransport(
                    onWebTransport = { offer -> offer.accept { serverEnd.complete(awaitEnd()) } },
                ) {
                    withSession(request) {
                        assertEquals(
                            1,
                            assertIs<ShutdownReport.Clean.HandedOver>(close(WebTransportAppErrorCode(42u), said("all done"))).connections,
                        )
                        assertEquals<EndCode>(RawCode(42), assertIs<End.WeClosed>(awaitEnd()).code)
                        // Held until the capsule and FIN have reached the server, the condition asserted below.
                        assertPeerClosed(42, "all done", ended(serverEnd))
                    }.session()
                }
            }
        }

    @Test
    fun webTransport_serverCloses_clientObservesCodeAndReason() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val end =
                    viaWebTransport(
                        onWebTransport = { offer ->
                            offer.accept {
                                close(WebTransportAppErrorCode(7u), said("server bye"))
                            }
                        },
                    ) {
                        withSession(request) { withTimeout(5.seconds.scaled) { awaitEnd() } }.session()
                    }
                assertPeerClosed(7, "server bye", end)
            }
        }

    @Test
    fun webTransport_serverDrains_clientObservesDrainThenBothCloseCleanly() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val serverEnd = CompletableDeferred<End>()
                viaWebTransport(
                    onWebTransport = { offer ->
                        offer.accept {
                            assertEquals(Outcome.Ok, drain())
                            serverEnd.complete(awaitEnd())
                        }
                    },
                ) {
                    withSession(request) {
                        assertEquals(Outcome.Ok, withTimeout(5.seconds.scaled) { awaitDrain() })
                        // The peer's drain asks; it does not close.
                        assertSame(SessionState.Draining, core.state())
                        assertEquals(
                            1,
                            assertIs<ShutdownReport.Clean.HandedOver>(
                                close(WebTransportAppErrorCode.None, said("drained, closing")),
                            ).connections,
                        )
                        assertPeerClosed(0, "drained, closing", ended(serverEnd))
                    }.session()
                }
            }
        }

    /** A client's owner that ends in order asks for its session to be wound down: the server hears of it while the session is open. */
    @Test
    fun webTransport_clientsOwnerDrains_serverObservesDrain() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val serverSaw = CompletableDeferred<SessionState>()
                val end =
                    viaWebTransport(
                        onWebTransport = { offer ->
                            offer.accept {
                                assertEquals(Outcome.Ok, withTimeout(5.seconds.scaled) { awaitDrain() })
                                serverSaw.complete((this as Http3WebTransportSession).core.state())
                                close(WebTransportAppErrorCode.None, said("server done"))
                            }
                        },
                    ) {
                        withSession(request) {
                            repeat(2) { assertEquals(Outcome.Ok, core.askDrain()) }
                            // Only the server's close may end a session this side only drained.
                            withTimeout(5.seconds.scaled) { awaitEnd() }
                        }.session()
                    }
                assertPeerClosed(0, "server done", end)
                assertSame(
                    SessionState.Draining,
                    withTimeout(5.seconds.scaled) {
                        serverSaw.await()
                    },
                    "the server sees the drain while the session is open",
                )
            }
        }

    @Test
    fun webTransport_drainKeepsTheTransportUsable() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val reply =
                    viaWebTransport(
                        onWebTransport = { offer ->
                            offer.accept {
                                assertEquals(Outcome.Ok, drain())
                                this.echoFirstStream()
                                awaitEnd()
                            }
                        },
                    ) {
                        withSession(request) {
                            withTimeout(5.seconds.scaled) { awaitDrain() }
                            assertSame(SessionState.Draining, core.state())
                            val stream = this.openedStream()
                            stream.send.writeLast("after-drain")
                            withTimeout(5.seconds.scaled) { stream.receive.readText() }.text
                        }.session()
                    }
                assertEquals("echo:after-drain", reply)
            }
        }

    @Test
    fun webTransport_awaitDrain_answersTheEndWhenTheSessionClosesUndrained() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val answer =
                    viaWebTransport(
                        onWebTransport = { offer -> offer.accept { close(WebTransportAppErrorCode(0u), said("no drain")) } },
                    ) {
                        withSession(request) {
                            val end = withTimeout(5.seconds.scaled) { awaitEnd() }
                            // No drain is ever asked: the wait ends with the session instead of hanging.
                            end to withTimeout(5.seconds.scaled) { awaitDrain() }
                        }.session()
                    }
                assertSame<Any>(answer.first, answer.second.fold({ fail("a drain nobody asked for") }, { it }))
            }
        }

    // --- ALPN demux: raw QUIC, HTTP/3 and WebTransport behind one UDP port ---

    /**
     * One listener offers `h3` and a raw application protocol. An `h3` connection is served by the production
     * [serveHttp3], where a plain request and a WebTransport session share the one connection, split by Extended CONNECT;
     * a `raw-echo` connection is a plain QUIC stream echo. The server's event log shows one `h3` connection carrying both.
     */
    @Test
    fun alpnDemux_rawQuicHttp3AndWebTransportShareOnePort() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val events = Channel<String>(Channel.UNLIMITED)
                val serverOptions =
                    QuicServerOptions.Default
                        .withIdleTimeout((IdleTimeout.After.of(10.seconds.scaled) as IdleTimeout.After.Made.Ok).timeout)
                        .forHttp3Server(WebTransportTransport.On)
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
                                    Http3Alpn -> {
                                        events.send("h3-connection")
                                        serveHttp3(
                                            connectionOptions = connectionOptions,
                                            http3 = H3ServerSettings.Default.withWebTransport(on),
                                            onWebTransport = { offer ->
                                                events.send("wt-connect:${offer.path}")
                                                offer.accept {
                                                    this.echoFirstStream()
                                                    awaitEnd()
                                                }
                                            },
                                        ) {
                                            events.send("h3-request:${request.head.target.text}")
                                            val body = textBuffer("h3:${request.head.target.text}")
                                            try {
                                                respond(h3Head(Status(200), Fields.Empty), body)
                                            } finally {
                                                body.freeIfNeeded()
                                            }
                                        }
                                    }
                                    else -> {
                                        events.send("raw-connection")
                                        acceptEachStream {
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
                        }
                    try {
                        // One HTTP/3 connection does a plain request and a WebTransport session.
                        val h3 =
                            connectHttp3(
                                "localhost",
                                port,
                                clientQuicOptions,
                                connectionOptions,
                                15.seconds.scaled,
                                webTransport = on,
                            ) {
                                val response =
                                    request(
                                        Http3Request(
                                            method = Method.Get,
                                            authority = Authority("localhost"),
                                            path = RequestTarget("/shared"),
                                        ),
                                    )
                                val plain =
                                    try {
                                        val body =
                                            response.body
                                                .retainAll(64.MiB)
                                                .orReturn { throw AssertionError("body: $it") }
                                                .use { it.contiguous() }
                                        val text = body.readText(body.remaining())
                                        body.freeIfNeeded()
                                        response.status.code to text
                                    } finally {
                                        response.close()
                                    }
                                val echoed =
                                    withSession(request) {
                                        val stream = this.openedStream()
                                        stream.send.writeLast("hello")
                                        withTimeout(5.seconds.scaled) { stream.receive.readText() }.text
                                    }.session()
                                plain to echoed
                            }
                        assertEquals(200 to "h3:/shared", h3.first, "plain HTTP/3 served on the shared port")
                        assertEquals("echo:hello", h3.second, "WebTransport served on the same connection")

                        val rawOptions =
                            QuicClientOptions.Default
                                .withCertificateCheck(CertificateCheck.Skipped)
                                .withIdleTimeout((IdleTimeout.After.of(10.seconds.scaled) as IdleTimeout.After.Made.Ok).timeout)
                        val raw =
                            connectQuic(
                                Quiche,
                                Dial("localhost", port),
                                Alpn("raw-echo"),
                                rawOptions,
                                TransportConfig.Default.withConnectTimeout(15.seconds.scaled),
                            ) {
                                openStream {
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
                            }.getOrElse { fail("raw QUIC client not connected: $it") }
                        assertEquals("raw:ping", raw)

                        val seen = mutableListOf<String>()
                        while (true) seen.add(events.tryReceive().getOrNull() ?: break)
                        assertEquals(listOf("h3-connection", "h3-request:/shared", "wt-connect:/wt", "raw-connection"), seen)
                    } finally {
                        serverJob.cancel()
                    }
                }
            }
        }

    // --- Memory ---

    /** Counts what is out, on any thread. */
    private class CountsOut(
        private val from: BufferFactory = BufferFactory.deterministic(),
    ) : BufferFactory by from {
        private val out = AtomicInt(0)
        val now: Int get() = out.load()

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            out.addAndFetch(1)
            return Counted(from.allocate(size, byteOrder))
        }

        private inner class Counted(
            private val inner: PlatformBuffer,
        ) : PlatformBuffer by inner,
            BufferWrapper {
            private val given = AtomicInt(0)

            override fun wrapped(): PlatformBuffer = inner

            override fun freeNativeMemory() {
                if (given.exchange(1) != 0) return
                out.addAndFetch(-1)
                inner.freeNativeMemory()
            }
        }

        /** Suspends until at most [atMost] are out (the give-back is the event); how many are out then, or when none comes. */
        suspend fun awaitAtMost(atMost: Int): Int {
            withTimeoutOrNull(5.seconds.scaled) { while (now > atMost) yield() }
            return now
        }
    }

    private object Number : Codec<Int> {
        override val wireSize: WireSize = WireSize.exact(4.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: Int,
            context: EncodeContext,
        ) {
            buffer.writeInt(value)
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Int = buffer.readInt()
    }

    /** Many streams of one session, each asked and answered with a value: neither end keeps memory for a stream that is over. */
    @Test
    fun endedStreamsKeepNoMemoryOnEitherEnd() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val clientMemory = CountsOut()
                val serverMemory = CountsOut()
                bindHttp3(
                    port = 0,
                    tlsConfig = testTlsConfig(),
                    quicOptions = serverQuicOptions,
                    connectionOptions = TransportConfig.Default.withBufferFactory(serverMemory),
                    webTransport = on,
                    onWebTransport = { offer ->
                        offer.accept {
                            acceptEach { stream ->
                                stream.receive.read(atLeast = 4) { readInt() }.fold({ asked ->
                                    stream.send.write(asked + 1, Number).fold({ }, { })
                                }, { })
                                stream.send.closeWrite().fold({ }, { })
                                // To the opener's end: a block that returns before it stops the opener, whose finish then answers that stop.
                                stream.receive.read { skip() }.fold({ }, { })
                            }
                        }
                    },
                    onRequest = { respond(h3Head(Status(404))) },
                ) {
                    connectHttp3(
                        "localhost",
                        port.number,
                        clientQuicOptions,
                        TransportConfig.Default.withBufferFactory(clientMemory),
                        15.seconds.scaled,
                        webTransport = on,
                    ) {
                        withSession(request) {
                            suspend fun ask(times: Int) =
                                repeat(times) { asked ->
                                    val stream = openedStream()
                                    stream.send.write(asked, Number).fold({ }, { fail("not sent: $it") })
                                    stream.send.closeWrite().fold({ }, { fail("not finished: $it") })
                                    assertEquals(
                                        asked + 1,
                                        stream.receive.read(atLeast = 4) { readInt() }.fold({ it }, { fail("no answer: $it") }),
                                    )
                                    stream.receive.read { skip() }.fold({ }, { })
                                }
                            ask(WARM_STREAMS)
                            val client = clientMemory.now + MORE_STREAMS / 4
                            val server = serverMemory.now + MORE_STREAMS / 4
                            ask(MORE_STREAMS)
                            val clientLeft = clientMemory.awaitAtMost(client)
                            val serverLeft = serverMemory.awaitAtMost(server)
                            assertTrue(
                                clientLeft <= client && serverLeft <= server,
                                "$MORE_STREAMS more streams: client $clientLeft (at most $client), server $serverLeft (at most $server)",
                            )
                        }.session()
                    }
                }
            }
        }

    private companion object {
        const val WARM_STREAMS = 20
        const val MORE_STREAMS = 100
    }
}

private fun said(text: String): WebTransportCloseText = WebTransportCloseText.of(text).getOrElse { error("refused: $it") }
