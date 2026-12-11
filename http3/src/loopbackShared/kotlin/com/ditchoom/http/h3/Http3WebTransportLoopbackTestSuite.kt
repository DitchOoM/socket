package com.ditchoom.http.h3

import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.forHttp3Server
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.http.h3.webtransport.DrainBy
import com.ditchoom.http.h3.webtransport.SessionDatagrams
import com.ditchoom.http.h3.webtransport.WebTransportAnswer
import com.ditchoom.http.h3.webtransport.WebTransportAppErrorCode
import com.ditchoom.http.h3.webtransport.WebTransportClose
import com.ditchoom.http.h3.webtransport.WebTransportCloseOf
import com.ditchoom.http.h3.webtransport.WebTransportCloseOutcome
import com.ditchoom.http.h3.webtransport.WebTransportConnect
import com.ditchoom.http.h3.webtransport.WebTransportConnectFailure
import com.ditchoom.http.h3.webtransport.WebTransportDatagramDelivery
import com.ditchoom.http.h3.webtransport.WebTransportDatagramSend
import com.ditchoom.http.h3.webtransport.WebTransportDrain
import com.ditchoom.http.h3.webtransport.WebTransportDrainAsk
import com.ditchoom.http.h3.webtransport.WebTransportGone
import com.ditchoom.http.h3.webtransport.WebTransportIncomingStream
import com.ditchoom.http.h3.webtransport.WebTransportLife
import com.ditchoom.http.h3.webtransport.WebTransportLimits
import com.ditchoom.http.h3.webtransport.WebTransportOffer
import com.ditchoom.http.h3.webtransport.WebTransportRead
import com.ditchoom.http.h3.webtransport.WebTransportReceiveStream
import com.ditchoom.http.h3.webtransport.WebTransportRefusal
import com.ditchoom.http.h3.webtransport.WebTransportReject
import com.ditchoom.http.h3.webtransport.WebTransportRequest
import com.ditchoom.http.h3.webtransport.WebTransportRequirement
import com.ditchoom.http.h3.webtransport.WebTransportSendStream
import com.ditchoom.http.h3.webtransport.WebTransportSession
import com.ditchoom.http.h3.webtransport.WebTransportSessionEnd
import com.ditchoom.http.h3.webtransport.WebTransportStream
import com.ditchoom.http.h3.webtransport.WebTransportStreamCode
import com.ditchoom.http.h3.webtransport.WebTransportStreamOpen
import com.ditchoom.http.h3.webtransport.WebTransportSubprotocol
import com.ditchoom.http.h3.webtransport.WebTransportTransport
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.http.h3.webtransport.WebTransportVersion
import com.ditchoom.http.h3.webtransport.WebTransportWrite
import com.ditchoom.http.h3.webtransport.read
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.connect
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.readEach
import com.ditchoom.testkit.scaled
import com.ditchoom.transport.ApplicationProtocol
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * WebTransport over HTTP/3 on a real QUIC connection: a [com.ditchoom.http.h3.client.withHttp3Connection] client opening
 * sessions on a [com.ditchoom.http.h3.server.withHttp3Server] that answers each Extended CONNECT through its
 * `onWebTransport` handler. Both ends are the production entry points, so the wiring (SETTINGS, QUIC options, the
 * CONNECT's answer, streams and datagrams) is proved end to end, on each platform that subclasses this.
 */
abstract class Http3WebTransportLoopbackTestSuite : Http3LoopbackHarness() {
    private val on = WebTransportUse.On(WebTransportLimits(sessions = 4u))
    private val request = WebTransportRequest(authority = "localhost", path = "/wt")

    /** Serves [onWebTransport] with WebTransport as [serverUse] says and runs [client] against it; [afterClient] runs beside the server. */
    private suspend fun <R> viaWebTransport(
        serverUse: WebTransportUse = on,
        clientUse: WebTransportUse = on,
        onWebTransport: suspend (WebTransportOffer) -> Unit,
        afterClient: suspend (R) -> Unit = {},
        client: suspend Http3Connection.() -> R,
    ): R =
        withHttp3Server(
            port = 0,
            tlsConfig = testTlsConfig(),
            quicOptions = serverQuicOptions,
            connectionOptions = connectionOptions,
            webTransport = serverUse,
            onWebTransport = onWebTransport,
            onRequest = { response.send(404) },
        ) {
            val result =
                withHttp3Connection(
                    "localhost",
                    port,
                    clientQuicOptions,
                    connectionOptions,
                    15.seconds.scaled,
                    webTransport = clientUse,
                    block = client,
                )
            afterClient(result)
            result
        }

    private fun <T> WebTransportConnect<T>.session(): T = (this as? WebTransportConnect.Established<T>)?.value ?: fail("no session: $this")

    private fun close(
        code: UInt,
        reason: String,
    ): WebTransportClose = assertIs<WebTransportCloseOf.Made>(WebTransportClose.of(code, reason)).close

    private suspend fun WebTransportSendStream.writeText(
        text: String,
        end: SendEnd = SendEnd.More,
    ) {
        val buffer = textBuffer(text)
        try {
            assertEquals(WebTransportWrite.Written, write(buffer, end))
        } finally {
            buffer.freeIfNeeded()
        }
    }

    /** What a stream's receiving side gave: its text, and why it gave no more. */
    private class ReadText(
        val text: String,
        val end: WebTransportRead.NoData,
    )

    private suspend fun WebTransportReceiveStream.readText(): ReadText {
        val text = StringBuilder()
        while (true) {
            val end = read { text.append(it.readString(it.remaining(), Charset.UTF8)) }.fold<WebTransportRead.NoData?>({ null }, { it })
            if (end != null) return ReadText(text.toString(), end)
        }
    }

    private fun WebTransportIncomingStream.receiving(): WebTransportReceiveStream =
        when (this) {
            is WebTransportStream -> receive
            is WebTransportReceiveStream -> this
        }

    /** Runs [handler] on the first stream the peer opens in this session and answers its value; the session stays open. */
    private suspend fun <T> WebTransportSession.onFirstStream(handler: suspend (WebTransportIncomingStream) -> T): T =
        coroutineScope {
            val first = CompletableDeferred<T>()
            val handling = launch { handleStreams { first.complete(handler(it)) } }
            try {
                withTimeout(5.seconds.scaled) { first.await() }
            } finally {
                handling.cancel()
            }
        }

    /** Reads the first stream's text, answers `echo:` and it back, and finishes. */
    private suspend fun WebTransportSession.echoFirstStream() =
        onFirstStream { incoming ->
            val stream = incoming as WebTransportStream
            stream.send.writeText("echo:${stream.receive.readText().text}", SendEnd.Finish)
        }

    private suspend fun WebTransportSession.openedStream(): WebTransportStream =
        (openStream() as? WebTransportStreamOpen.Opened)?.stream ?: fail("no stream opened")

    // --- Establishing a session ---

    @Test
    fun webTransport_establishSession_happyPath() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val serverSaw = CompletableDeferred<Triple<String, String, Long>>()
                viaWebTransport(
                    onWebTransport = { offer ->
                        offer.accept { session ->
                            serverSaw.complete(Triple(offer.authority, offer.path, session.facts.id.connectStream.id))
                            session.awaitEnd()
                        }
                    },
                ) {
                    val connected = connectWebTransport(request) { it.facts }
                    val facts = assertIs<WebTransportConnect.Established<*>>(connected).facts
                    assertEquals(WebTransportVersion.Legacy, facts.version)
                    assertEquals(WebTransportSubprotocol.None, facts.subprotocol)
                    val (authority, path, serverId) = withTimeout(5.seconds.scaled) { serverSaw.await() }
                    assertEquals("localhost", authority)
                    assertEquals("/wt", path)
                    assertEquals(facts.id.connectStream.id, serverId, "the CONNECT stream's id is the session id on both ends")
                }
            }
        }

    @Test
    fun webTransport_serverRejects_typedConnectRejected() =
        runHttp3LoopbackTest {
            wrapTestBody {
                for (status in listOf(401, 403, 404)) {
                    viaWebTransport(onWebTransport = { assertEquals(WebTransportReject.Rejected, it.reject(status)) }) {
                        // Identical input answers an equal typed failure, every time, on the same connection.
                        repeat(2) {
                            val answer = connectWebTransport(request) { fail("a rejected CONNECT runs no block") }
                            val failed = assertIs<WebTransportConnect.Failed>(answer)
                            val rejected = assertIs<WebTransportConnectFailure.Rejected>(failed.failure)
                            assertEquals(status, rejected.status)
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
                    val failed = assertIs<WebTransportConnect.Failed>(connectWebTransport(request) { })
                    assertEquals(404, assertIs<WebTransportConnectFailure.Rejected>(failed.failure).status)
                }
            }
        }

    @Test
    fun webTransport_peerWithoutSupport_isRefusedBeforeAnythingIsSent() =
        runHttp3LoopbackTest {
            wrapTestBody {
                // The server runs plain HTTP/3: no WebTransport setting, no datagrams.
                viaWebTransport(serverUse = WebTransportUse.Off, onWebTransport = { fail("the server advertises no WebTransport") }) {
                    val refused = assertIs<WebTransportConnect.Refused>(connectWebTransport(request) { })
                    val lacks = assertIs<WebTransportRefusal.PeerLacks>(refused.refusal)
                    assertEquals(
                        setOf(
                            WebTransportRequirement.ExtendedConnect,
                            WebTransportRequirement.HttpDatagrams,
                            WebTransportRequirement.WebTransportSetting,
                            WebTransportRequirement.TransportDatagrams,
                        ),
                        lacks.missing,
                    )
                    // Nothing was sent: the connection serves its next request as if it had never been asked.
                    val response = request(Http3Request(method = "GET", authority = "localhost", path = "/after"))
                    try {
                        assertEquals(404, response.status)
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
                    val refused = assertIs<WebTransportConnect.Refused>(connectWebTransport(request) { })
                    assertEquals(WebTransportRefusal.NotEnabledLocally, refused.refusal)
                    assertIs<WebTransportConnect.Refused>(connectWebTransport(request))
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
                        offer.accept { session ->
                            serverIds.trySend(session.facts.id.connectStream.id)
                            session.awaitEnd()
                        }
                    },
                ) {
                    val (a, b) =
                        connectWebTransport(WebTransportRequest("localhost", "/a")) { first ->
                            connectWebTransport(WebTransportRequest("localhost", "/b")) { second ->
                                first.facts.id to second.facts.id
                            }.session()
                        }.session()
                    assertNotEquals(a, b, "two sessions on one connection have distinct ids")
                    val seen = withTimeout(5.seconds.scaled) { setOf(serverIds.receive(), serverIds.receive()) }
                    assertEquals(setOf(a.connectStream.id, b.connectStream.id), seen)
                }
            }
        }

    @Test
    fun webTransport_sessionLimit_refusesTheNextSessionTyped() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val one = WebTransportUse.On(WebTransportLimits(sessions = 1u))
                viaWebTransport(clientUse = one, onWebTransport = { offer -> offer.accept { it.awaitEnd() } }) {
                    connectWebTransport(request) {
                        val second = assertIs<WebTransportConnect.Refused>(connectWebTransport(request) { })
                        assertEquals(WebTransportRefusal.SessionLimit(1u), second.refusal)
                    }.session()
                }
            }
        }

    @Test
    fun webTransport_subprotocol_isOfferedAndTheServersChoiceIsKnown() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val offered = CompletableDeferred<List<String>>()
                viaWebTransport(
                    onWebTransport = { offer ->
                        offered.complete(offer.offeredSubprotocols)
                        offer.accept(WebTransportAnswer(subprotocol = WebTransportSubprotocol.Chosen("b"))) { it.awaitEnd() }
                    },
                ) {
                    val connected = connectWebTransport(WebTransportRequest("localhost", "/wt", subprotocols = listOf("a", "b"))) { }
                    val facts = assertIs<WebTransportConnect.Established<*>>(connected).facts
                    assertEquals(WebTransportSubprotocol.Chosen("b"), facts.subprotocol)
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
                            offer.accept { session ->
                                session.echoFirstStream()
                                session.awaitEnd()
                            }
                        },
                    ) {
                        connectWebTransport(request) { session ->
                            val stream = session.openedStream()
                            stream.send.writeText("hello", SendEnd.Finish)
                            withTimeout(5.seconds.scaled) { stream.receive.readText() }
                        }.session()
                    }
                assertEquals("echo:hello", reply.text)
                assertEquals(WebTransportRead.End.PeerFinished, reply.end)
            }
        }

    @Test
    fun webTransport_clientOpensUniStream_serverReceives() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val serverGot = CompletableDeferred<String>()
                viaWebTransport(
                    onWebTransport = { offer ->
                        offer.accept { session ->
                            serverGot.complete(session.onFirstStream { it.receiving().readText().text })
                            session.awaitEnd()
                        }
                    },
                ) {
                    connectWebTransport(request) { session ->
                        val opened = session.openSendStream { it.writeText("uni-payload", SendEnd.Finish) }
                        assertIs<WebTransportStreamOpen.Opened<Unit>>(opened)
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
                            offer.accept { session ->
                                session.openSendStream { it.writeText("from-server", SendEnd.Finish) }
                                session.awaitEnd()
                            }
                        },
                    ) {
                        connectWebTransport(request) { session ->
                            session.onFirstStream { it.receiving().readText().text }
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
                val expected = WebTransportStreamCode.Application(wtCode)
                val observed =
                    viaWebTransport(
                        onWebTransport = { offer ->
                            offer.accept { session ->
                                session.onFirstStream { incoming ->
                                    val stream = incoming as WebTransportStream
                                    withTimeout(5.seconds.scaled) { stream.receive.read { it.remaining() } }
                                    stream.receive.stop(wtCode)
                                    stream.send.reset(wtCode)
                                }
                                session.awaitEnd()
                            }
                        },
                    ) {
                        connectWebTransport(request) { session ->
                            val stream = session.openedStream()
                            stream.send.writeText("hello")
                            // Keep writing until the peer's STOP_SENDING surfaces, decoded back to the application's code.
                            val stopped =
                                withTimeout(5.seconds.scaled) {
                                    while (true) {
                                        val written = stream.send.write(textBuffer("x"))
                                        if (written is WebTransportGone.PeerStopped) return@withTimeout written.code
                                        delay(25)
                                    }
                                    @Suppress("UNREACHABLE_CODE")
                                    error("unreachable")
                                }
                            val reset = withTimeout(5.seconds.scaled) { stream.receive.readText() }
                            stopped to reset.end
                        }.session()
                    }
                assertEquals(expected, observed.first)
                assertEquals(WebTransportRead.End.PeerReset(expected), observed.second)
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
                            offer.accept { session ->
                                val queued = session.datagrams as SessionDatagrams.Queued
                                val text =
                                    queued
                                        .receive {
                                            it.readString(
                                                it.remaining(),
                                                Charset.UTF8,
                                            )
                                        }.fold({ it }, { fail("no datagram: $it") })
                                val pong = textBuffer("pong:$text")
                                try {
                                    assertEquals(WebTransportDatagramSend.Sent, session.datagrams.send(pong))
                                } finally {
                                    pong.freeIfNeeded()
                                }
                                session.awaitEnd()
                            }
                        },
                    ) {
                        connectWebTransport(request) { session ->
                            val ping = textBuffer("ping")
                            try {
                                assertEquals(WebTransportDatagramSend.Sent, session.datagrams.send(ping))
                            } finally {
                                ping.freeIfNeeded()
                            }
                            val queued = session.datagrams as SessionDatagrams.Queued
                            withTimeout(5.seconds.scaled) {
                                queued.receive { it.readString(it.remaining(), Charset.UTF8) }.fold({ it }, { fail("no datagram: $it") })
                            }
                        }.session()
                    }
                assertEquals("pong:ping", reply)
            }
        }

    @Test
    fun webTransport_directDatagramReceiver_isLentTheBytesWithoutACopy() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val lent = CompletableDeferred<String>()
                val answer =
                    WebTransportAnswer(
                        datagrams = WebTransportDatagramDelivery.Direct { lent.complete(it.readString(it.remaining(), Charset.UTF8)) },
                    )
                viaWebTransport(onWebTransport = { offer -> offer.accept(answer) { it.awaitEnd() } }) {
                    connectWebTransport(request) { session ->
                        // Datagrams are unreliable: send until the receiver has the one it is told of.
                        withTimeout(5.seconds.scaled) {
                            while (!lent.isCompleted) {
                                val ping = textBuffer("lent")
                                try {
                                    assertEquals(WebTransportDatagramSend.Sent, session.datagrams.send(ping))
                                } finally {
                                    ping.freeIfNeeded()
                                }
                                delay(25)
                            }
                        }
                        assertEquals("lent", lent.await())
                    }.session()
                }
            }
        }

    // --- Closing and draining ---

    @Test
    fun webTransport_clientCloses_serverObservesCodeAndReason() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val serverEnd = CompletableDeferred<WebTransportSessionEnd>()
                viaWebTransport(
                    onWebTransport = { offer -> offer.accept { serverEnd.complete(it.awaitEnd()) } },
                ) {
                    val session = connectWebTransport(request).session()
                    assertEquals(WebTransportCloseOutcome.Closed, session.close(close(42u, "all done")))
                    assertIs<WebTransportLife.Ended>(session.life())
                    // Held until the capsule and FIN have reached the server, the condition asserted below.
                    assertEquals(
                        WebTransportSessionEnd.ByPeer(close(42u, "all done")),
                        withTimeout(5.seconds.scaled) { serverEnd.await() },
                    )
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
                            offer.accept { session ->
                                session.close(close(7u, "server bye"))
                            }
                        },
                    ) {
                        connectWebTransport(request).session().let { withTimeout(5.seconds.scaled) { it.awaitEnd() } }
                    }
                assertEquals(WebTransportSessionEnd.ByPeer(close(7u, "server bye")), end)
            }
        }

    @Test
    fun webTransport_serverDrains_clientObservesDrainThenBothCloseCleanly() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val serverEnd = CompletableDeferred<WebTransportSessionEnd>()
                viaWebTransport(
                    onWebTransport = { offer ->
                        offer.accept { session ->
                            assertEquals(WebTransportDrainAsk.Asked, session.drain())
                            serverEnd.complete(session.awaitEnd())
                        }
                    },
                ) {
                    val session = connectWebTransport(request).session()
                    assertEquals(WebTransportDrain.Asked(DrainBy.PeerSession), withTimeout(5.seconds.scaled) { session.awaitDrain() })
                    // The peer's drain asks; it does not close.
                    assertEquals(WebTransportLife.Draining(DrainBy.PeerSession), session.life())
                    assertEquals(WebTransportCloseOutcome.Closed, session.close(close(0u, "drained, closing")))
                    assertEquals(
                        WebTransportSessionEnd.ByPeer(close(0u, "drained, closing")),
                        withTimeout(5.seconds.scaled) { serverEnd.await() },
                    )
                }
            }
        }

    @Test
    fun webTransport_clientDrains_serverObservesDrain() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val serverSaw = CompletableDeferred<Pair<WebTransportDrain, WebTransportLife>>()
                val end =
                    viaWebTransport(
                        onWebTransport = { offer ->
                            offer.accept { session ->
                                val drain = withTimeout(5.seconds.scaled) { session.awaitDrain() }
                                serverSaw.complete(drain to session.life())
                                session.close(close(0u, "server done"))
                            }
                        },
                    ) {
                        val session = connectWebTransport(request).session()
                        assertEquals(WebTransportDrainAsk.Asked, session.drain())
                        assertEquals(WebTransportDrainAsk.AlreadyAsked, session.drain())
                        // Only the server's close may end a session this side only drained.
                        withTimeout(5.seconds.scaled) { session.awaitEnd() }
                    }
                assertEquals(WebTransportSessionEnd.ByPeer(close(0u, "server done")), end)
                val (drain, life) = withTimeout(5.seconds.scaled) { serverSaw.await() }
                assertEquals(WebTransportDrain.Asked(DrainBy.PeerSession), drain)
                assertEquals(WebTransportLife.Draining(DrainBy.PeerSession), life, "the server sees the drain while the session is open")
            }
        }

    @Test
    fun webTransport_drainKeepsTheTransportUsable() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val reply =
                    viaWebTransport(
                        onWebTransport = { offer ->
                            offer.accept { session ->
                                session.drain()
                                session.echoFirstStream()
                                session.awaitEnd()
                            }
                        },
                    ) {
                        connectWebTransport(request) { session ->
                            withTimeout(5.seconds.scaled) { session.awaitDrain() }
                            assertEquals(WebTransportLife.Draining(DrainBy.PeerSession), session.life())
                            val stream = session.openedStream()
                            stream.send.writeText("after-drain", SendEnd.Finish)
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
                        onWebTransport = { offer -> offer.accept { it.close(close(0u, "no drain")) } },
                    ) {
                        val session = connectWebTransport(request).session()
                        val end = withTimeout(5.seconds.scaled) { session.awaitEnd() }
                        // No drain is ever asked: the wait ends with the session instead of hanging.
                        end to withTimeout(5.seconds.scaled) { session.awaitDrain() }
                    }
                assertEquals(WebTransportDrain.Ended(answer.first), answer.second)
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
                    QuicOptions.Default
                        .withPeerVerification(PeerVerification.Skipped)
                        .withIdleTimeout(IdleTimeout.After(10.seconds.scaled))
                        .forHttp3Server(WebTransportTransport.On)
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
                                    ApplicationProtocol.H3 -> {
                                        events.send("h3-connection")
                                        serveHttp3(
                                            connectionOptions = connectionOptions,
                                            webTransport = on,
                                            onWebTransport = { offer ->
                                                events.send("wt-connect:${offer.path}")
                                                offer.accept { session ->
                                                    session.echoFirstStream()
                                                    session.awaitEnd()
                                                }
                                            },
                                        ) {
                                            events.send("h3-request:${request.path}")
                                            val body = textBuffer("h3:${request.path}")
                                            try {
                                                response.send(200, body = body)
                                            } finally {
                                                body.freeIfNeeded()
                                            }
                                        }
                                    }
                                    else -> {
                                        events.send("raw-connection")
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
                        }
                    try {
                        // One HTTP/3 connection does a plain request and a WebTransport session.
                        val h3 =
                            withHttp3Connection(
                                "localhost",
                                port,
                                clientQuicOptions,
                                connectionOptions,
                                15.seconds.scaled,
                                webTransport = on,
                            ) {
                                val response = request(Http3Request(method = "GET", authority = "localhost", path = "/shared"))
                                val plain =
                                    try {
                                        val body = response.readFullBody()
                                        val text = body.readString(body.remaining(), Charset.UTF8)
                                        body.freeIfNeeded()
                                        response.status to text
                                    } finally {
                                        response.close()
                                    }
                                val echoed =
                                    connectWebTransport(request) { session ->
                                        val stream = session.openedStream()
                                        stream.send.writeText("hello", SendEnd.Finish)
                                        withTimeout(5.seconds.scaled) { stream.receive.readText() }.text
                                    }.session()
                                plain to echoed
                            }
                        assertEquals(200 to "h3:/shared", h3.first, "plain HTTP/3 served on the shared port")
                        assertEquals("echo:hello", h3.second, "WebTransport served on the same connection")

                        val rawOptions =
                            QuicOptions.Default
                                .withPeerVerification(PeerVerification.Skipped)
                                .withIdleTimeout(IdleTimeout.After(10.seconds.scaled))
                        val raw =
                            QuicConnection
                                .connect(
                                    Quiche,
                                    "localhost",
                                    port,
                                    Alpn("raw-echo"),
                                    rawOptions,
                                    TransportConfig.Default.withConnectTimeout(15.seconds.scaled),
                                ) {
                                    openStream { (send, receive) ->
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
}
