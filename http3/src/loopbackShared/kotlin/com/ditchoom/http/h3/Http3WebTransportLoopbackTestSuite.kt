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
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.http.h3.webtransport.DrainBy
import com.ditchoom.http.h3.webtransport.SessionDatagrams
import com.ditchoom.http.h3.webtransport.WebTransportAnswer
import com.ditchoom.http.h3.webtransport.WebTransportClose
import com.ditchoom.http.h3.webtransport.WebTransportCloseOf
import com.ditchoom.http.h3.webtransport.WebTransportCloseOutcome
import com.ditchoom.http.h3.webtransport.WebTransportConnect
import com.ditchoom.http.h3.webtransport.WebTransportConnectFailure
import com.ditchoom.http.h3.webtransport.WebTransportDatagramDelivery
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
import com.ditchoom.http.h3.webtransport.WebTransportStreamOpen
import com.ditchoom.http.h3.webtransport.WebTransportSubprotocol
import com.ditchoom.http.h3.webtransport.WebTransportTransport
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.http.h3.webtransport.WebTransportVersion
import com.ditchoom.http.h3.webtransport.WebTransportWrite
import com.ditchoom.http.h3.webtransport.neutral
import com.ditchoom.http.h3.webtransport.read
import com.ditchoom.io.Arrival
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.receive
import com.ditchoom.io.read
import com.ditchoom.io.retainAll
import com.ditchoom.io.write
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.openSendStream
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.readEach
import com.ditchoom.sansio.Fields
import com.ditchoom.testkit.scaled
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.webtransport.WebTransportAppErrorCode
import com.ditchoom.webtransport.WebTransportStreamCode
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
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.webtransport.WebTransportStream as NeutralWebTransportStream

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
            val end = read { text.append(readString()) }.fold<WebTransportRead.NoData?>({ null }, { it })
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
            val handling = launch { handleStreams { first.complete(handler(this)) } }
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
                        offer.accept {
                            serverSaw.complete(Triple(offer.authority.text, offer.path, this.facts.id.connectStream.id))
                            awaitEnd()
                        }
                    },
                ) {
                    val connected = connectWebTransport(request) { this.facts }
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
                    viaWebTransport(onWebTransport = { assertEquals(WebTransportReject.Rejected, it.reject(Status(status))) }) {
                        // Identical input answers an equal typed failure, every time, on the same connection.
                        repeat(2) {
                            val answer = connectWebTransport(request) { fail("a rejected CONNECT runs no block") }
                            val failed = assertIs<WebTransportConnect.Failed>(answer)
                            val rejected = assertIs<WebTransportConnectFailure.Rejected>(failed.failure)
                            assertEquals(status, rejected.status.code)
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
                    assertEquals(404, assertIs<WebTransportConnectFailure.Rejected>(failed.failure).status.code)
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
                    val refused = assertIs<WebTransportConnect.Refused>(connectWebTransport(request) { })
                    assertEquals(WebTransportRefusal.NotEnabledLocally, refused.refusal)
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
                            serverIds.trySend(this.facts.id.connectStream.id)
                            awaitEnd()
                        }
                    },
                ) {
                    val (a, b) =
                        connectWebTransport(WebTransportRequest(Authority("localhost"), "/a")) {
                            val first = facts.id
                            connectWebTransport(WebTransportRequest(Authority("localhost"), "/b")) {
                                first to facts.id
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
                val one = WebTransportUse.On(WebTransportLimits.Default.withSessions(1u))
                viaWebTransport(clientUse = one, onWebTransport = { offer -> offer.accept { awaitEnd() } }) {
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
                        offer.accept(WebTransportAnswer(subprotocol = WebTransportSubprotocol.Chosen("b"))) { awaitEnd() }
                    },
                ) {
                    val connected =
                        connectWebTransport(WebTransportRequest(Authority("localhost"), "/wt", subprotocols = listOf("a", "b"))) { }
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
                            offer.accept {
                                this.echoFirstStream()
                                awaitEnd()
                            }
                        },
                    ) {
                        connectWebTransport(request) {
                            val stream = this.openedStream()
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
                        offer.accept {
                            serverGot.complete(this.onFirstStream { it.receiving().readText().text })
                            awaitEnd()
                        }
                    },
                ) {
                    connectWebTransport(request) {
                        val opened = openSendStream { writeText("uni-payload", SendEnd.Finish) }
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
                            offer.accept {
                                openSendStream { this.writeText("from-server", SendEnd.Finish) }
                                awaitEnd()
                            }
                        },
                    ) {
                        connectWebTransport(request) {
                            this.onFirstStream { it.receiving().readText().text }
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
                            offer.accept {
                                this.onFirstStream { incoming ->
                                    val stream = incoming as WebTransportStream
                                    withTimeout(5.seconds.scaled) { stream.receive.read { remaining } }
                                    stream.receive.stop(wtCode)
                                    stream.send.reset(wtCode)
                                }
                                awaitEnd()
                            }
                        },
                    ) {
                        connectWebTransport(request) {
                            val stream = this.openedStream()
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
                            offer.accept {
                                val queued = datagrams as SessionDatagrams.Queued
                                val text =
                                    when (val got = queued.receive { it.payload.readString() }) {
                                        is DatagramReceipt.Received -> got.value
                                        is DatagramReceipt.Closed -> fail("no datagram: $got")
                                    }
                                val pong = textBuffer("pong:$text")
                                try {
                                    assertEquals(DatagramSend.Sent, datagrams.send(pong))
                                } finally {
                                    pong.freeIfNeeded()
                                }
                                awaitEnd()
                            }
                        },
                    ) {
                        connectWebTransport(request) {
                            val ping = textBuffer("ping")
                            try {
                                assertEquals(DatagramSend.Sent, datagrams.send(ping))
                            } finally {
                                ping.freeIfNeeded()
                            }
                            val queued = datagrams as SessionDatagrams.Queued
                            withTimeout(5.seconds.scaled) {
                                when (val got = queued.receive { it.payload.readString() }) {
                                    is DatagramReceipt.Received -> got.value
                                    is DatagramReceipt.Closed -> fail("no datagram: $got")
                                }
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
                        datagrams = WebTransportDatagramDelivery.Direct { lent.complete(readString()) },
                    )
                viaWebTransport(onWebTransport = { offer -> offer.accept(answer) { awaitEnd() } }) {
                    connectWebTransport(request) {
                        // Datagrams are unreliable: send until the receiver has the one it is told of.
                        withTimeout(5.seconds.scaled) {
                            while (!lent.isCompleted) {
                                val ping = textBuffer("lent")
                                try {
                                    assertEquals(DatagramSend.Sent, datagrams.send(ping))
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
                    onWebTransport = { offer -> offer.accept { serverEnd.complete(awaitEnd()) } },
                ) {
                    connectWebTransport(request) {
                        assertEquals(WebTransportCloseOutcome.Closed, close(close(42u, "all done")))
                        assertIs<WebTransportLife.Ended>(life())
                        // Held until the capsule and FIN have reached the server, the condition asserted below.
                        assertEquals(
                            WebTransportSessionEnd.ByPeer(close(42u, "all done")),
                            withTimeout(5.seconds.scaled) { serverEnd.await() },
                        )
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
                                this.close(close(7u, "server bye"))
                            }
                        },
                    ) {
                        connectWebTransport(request) { withTimeout(5.seconds.scaled) { awaitEnd() } }.session()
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
                        offer.accept {
                            assertEquals(WebTransportDrainAsk.Asked, this.drain())
                            serverEnd.complete(awaitEnd())
                        }
                    },
                ) {
                    connectWebTransport(request) {
                        assertEquals(WebTransportDrain.Asked(DrainBy.PeerSession), withTimeout(5.seconds.scaled) { awaitDrain() })
                        // The peer's drain asks; it does not close.
                        assertEquals(WebTransportLife.Draining(DrainBy.PeerSession), life())
                        assertEquals(WebTransportCloseOutcome.Closed, close(close(0u, "drained, closing")))
                        assertEquals(
                            WebTransportSessionEnd.ByPeer(close(0u, "drained, closing")),
                            withTimeout(5.seconds.scaled) { serverEnd.await() },
                        )
                    }.session()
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
                            offer.accept {
                                val drain = withTimeout(5.seconds.scaled) { awaitDrain() }
                                serverSaw.complete(drain to this.life())
                                this.close(close(0u, "server done"))
                            }
                        },
                    ) {
                        connectWebTransport(request) {
                            assertEquals(WebTransportDrainAsk.Asked, drain())
                            assertEquals(WebTransportDrainAsk.AlreadyAsked, drain())
                            // Only the server's close may end a session this side only drained.
                            withTimeout(5.seconds.scaled) { awaitEnd() }
                        }.session()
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
                            offer.accept {
                                this.drain()
                                this.echoFirstStream()
                                awaitEnd()
                            }
                        },
                    ) {
                        connectWebTransport(request) {
                            withTimeout(5.seconds.scaled) { awaitDrain() }
                            assertEquals(WebTransportLife.Draining(DrainBy.PeerSession), this.life())
                            val stream = this.openedStream()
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
                        onWebTransport = { offer -> offer.accept { this.close(close(0u, "no drain")) } },
                    ) {
                        connectWebTransport(request) {
                            val end = withTimeout(5.seconds.scaled) { awaitEnd() }
                            // No drain is ever asked: the wait ends with the session instead of hanging.
                            end to withTimeout(5.seconds.scaled) { awaitDrain() }
                        }.session()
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
                                            options = Http3ServerOptions.Default.withWebTransport(on),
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
                                    connectWebTransport(request) {
                                        val stream = this.openedStream()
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
                            neutral().acceptEach { arrival ->
                                val stream = (arrival as Arrival.Confirmed).stream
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
                        connectWebTransport(request) {
                            val session = neutral()

                            suspend fun ask(times: Int) =
                                repeat(times) { asked ->
                                    val stream = assertIs<StreamOpen.Opened<NeutralWebTransportStream>>(session.open()).stream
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
