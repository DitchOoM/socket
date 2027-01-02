@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.address.BindTo
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.http.FieldList
import com.ditchoom.http.Status
import com.ditchoom.http.Url
import com.ditchoom.http.h3.client.connectHttp3
import com.ditchoom.http.h3.h3Head
import com.ditchoom.http.h3.server.H3ServerSettings
import com.ditchoom.http.h3.servingHttp3
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.receive
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.sansio.FieldName
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.pathOf
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.webtransport.OfferNotTaken
import com.ditchoom.webtransport.SessionNotOpened
import com.ditchoom.webtransport.WebTransportAnswer
import com.ditchoom.webtransport.WebTransportAppErrorCode
import com.ditchoom.webtransport.WebTransportOffer
import com.ditchoom.webtransport.WebTransportOptions
import com.ditchoom.webtransport.WebTransportOrigin
import com.ditchoom.webtransport.WebTransportProtocol
import com.ditchoom.webtransport.WebTransportServerSession
import com.ditchoom.webtransport.WebTransportSession
import com.ditchoom.webtransport.connectWebTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/** WebTransport as an app has it, over a real http3 server: [connectWebTransport] in its forms, the owner, and failures. */
class Http3WebTransportFacadeTest {
    private fun certPath(name: String): String {
        val url = this::class.java.classLoader.getResource("certs/$name") ?: error("Test cert not found: certs/$name")
        return java.io.File(url.toURI()).absolutePath
    }

    private val tls = QuicTlsConfig.of(pemIdentity(pathOf(certPath("cert.crt")), pathOf(certPath("cert.key"))))
    private val client = QuicClientOptions.Default.withCertificateCheck(CertificateCheck.Skipped)
    private val engine = Http3WebTransport(Quiche, Http3WebTransportOptions.Default.withQuic(client))
    private val sessions = SessionOwner()

    @AfterTest
    fun endSessions() = recordedBlocking { sessions.end() }

    private fun text(value: String): ReadBuffer =
        BufferFactory.managed().allocate(value.length.bytes).also {
            it.writeText(value)
            it.resetForRead()
        }

    private fun ReadBuffer.string(): String = readText(remaining())

    /** A server whose sessions echo the first bidirectional stream as `echo:` + its text and echo datagrams as `pong:`. */
    private suspend fun <R> echoServer(
        accepting: Boolean = true,
        onSession: suspend (WebTransportServerSession) -> Unit = {},
        block: suspend (port: Int) -> R,
    ): R =
        servingHttp3(
            Quiche,
            tls = tls,
            at = BindTo.Ephemeral,
            quicOptions = QuicServerOptions.Default,
            http3 = H3ServerSettings.Default.withWebTransport(WebTransportUse.On()),
            onWebTransport = { offer ->
                if (accepting) {
                    offer.accept {
                        onSession(this)
                        acceptEach { stream ->
                            val read = stream.read { readString() }.fold({ it }, { "" })
                            val reply = text("echo:$read")
                            try {
                                stream.write(reply)
                            } finally {
                                reply.freeIfNeeded()
                            }
                        }
                    }
                } else {
                    offer.refuse(Status.Forbidden)
                }
            },
            onRequest = { respond(h3Head(Status.NotFound)) },
        ) { block(port.number) }.getOrElse { fail("server not serving: $it") }

    @Test
    fun connectAndTheBidiStreamEchoes() =
        recordedBlocking {
            echoServer { port ->
                val session = sessions.connect("https://localhost:$port/wt", client)
                try {
                    val stream = session.openBidiStream()
                    val out = text("hello")
                    stream.write(out)
                    out.freeIfNeeded()
                    val reply = withTimeout(10.seconds) { stream.read { readString() } }
                    assertEquals("echo:hello", reply.value())
                } finally {
                    assertEquals(1, assertIs<ShutdownReport.Clean.HandedOver>(session.close()).connections)
                }
            }
        }

    @Test
    fun theSessionBelongsToItsOwnerWhichAsksTheServerToDrainAndWaitsForTheServerToEndIt() =
        recordedBlocking {
            // The server ends its session when the owner's graceful end asks it to wind down (WT_DRAIN_SESSION): the end waits for that.
            echoServer(
                onSession = { server ->
                    server.awaitDrain()
                    server.close()
                },
            ) { port ->
                val session = sessions.connect("https://localhost:$port/", client)
                val report =
                    sessions.owner.shutdown(
                        com.ditchoom.transport.Shutdown
                            .Graceful(30.seconds),
                    )
                assertIs<End.PeerClosed>(session.awaitEnd(), "the server ended the session it was asked to wind down")
                // The session is the connection's to count (its bytes are in the connection's report), and the connection saw every byte acknowledged.
                assertEquals(
                    com.ditchoom.transport.ShutdownReport.Clean.Confirmed,
                    report,
                    "the session finished in flight: nothing was left",
                )
            }
        }

    @Test
    fun theBlockFormClosesTheSessionAndItsConnectionWhenItEnds() =
        recordedBlocking {
            echoServer { port ->
                var seen: WebTransportSession? = null
                val outcome =
                    connectWebTransport(engine, Url.Https("https://localhost:$port/wt")) {
                        seen = this
                        echo("block")
                    }
                assertEquals("echo:block", outcome.getOrElse { fail("no session: $it") })
                assertIs<End.WeClosed>(seen!!.awaitEnd(), "the session is closed when the block ends")
                Unit
            }
        }

    /** A block that threw closed nothing: the server is told of no close, clean or not, over a connection of its own and over a held one. */
    @Test
    fun aBlockThatThrowsIsNoCloseToTheServer() =
        recordedBlocking {
            val ends = Channel<End>(Channel.UNLIMITED)
            echoServer(onSession = { ends.send(it.awaitEnd()) }) { port ->
                val url = Url.Https("https://localhost:$port/wt")
                val bug = IllegalStateException("the app failed")
                assertSame(bug, assertFailsWith<IllegalStateException> { connectWebTransport<Unit>(engine, url) { throw bug } })
                connectHttp3(Quiche, url.origin, client, webTransport = WebTransportUse.On()) {
                    assertSame(
                        bug,
                        assertFailsWith<IllegalStateException> { connectWebTransport<Unit>(webTransportEngine(), url) { throw bug } },
                    )
                    val held = withTimeout(10.seconds) { listOf(ends.receive(), ends.receive()) }
                    for (end in held) assertTrue(end !is End.PeerClosed && end !== End.PeerFinished, "$end")
                    assertIs<End.PeerReset>(held.last(), "the held connection carries the reset")
                }.getOrElse { fail("no connection: $it") }
            }
            Unit
        }

    /** The connection is the session's own: its owner keeps nothing of a session that is over, so its own end has nothing to wait for. */
    @Test
    fun theConnectionOfASessionGoesWithTheSession() =
        recordedBlocking {
            echoServer { port ->
                val session = sessions.connect("https://localhost:$port/wt", client)
                session.close().let { }
                // Were the connection still open, this would wait for its peer to end it, up to the limit, and say so.
                val report =
                    withTimeout(30.seconds) {
                        sessions.owner.shutdown(
                            com.ditchoom.transport.Shutdown
                                .Graceful(60.seconds),
                        )
                    }
                assertEquals(com.ditchoom.transport.ShutdownReport.Clean.Confirmed, report)
            }
        }

    /**
     * A server whose every offer is answered by [handler], over real QUIC: what it answers is told to the test, and the client sees what the
     * server then did (every handler here ends by refusing with 403, so the client's connect ends).
     */
    private suspend fun offerServed(handler: suspend (WebTransportOffer) -> Unit) {
        servingHttp3(
            Quiche,
            tls = tls,
            at = BindTo.Ephemeral,
            quicOptions = QuicServerOptions.Default,
            http3 = H3ServerSettings.Default.withWebTransport(WebTransportUse.On()),
            onWebTransport = { offer ->
                handler(offer)
                offer.refuse(Status.Forbidden)
            },
            onRequest = { respond(h3Head(Status.NotFound)) },
        ) {
            val refused = sessions.owner.connectWebTransport(engine, Url.Https("https://localhost:${port.number}/wt"))
            assertEquals(SessionNotOpened.Refused(Status.Forbidden), refused.fold({ fail("a session was made") }, { it }))
        }.getOrElse { fail("server not serving: $it") }
    }

    /** A status that refuses nothing is not an answer: it is told, nothing is sent, and the offer is still there to be answered. */
    @Test
    fun anOfferRefusedWithAStatusThatRefusesNothingIsNotTakenAndStaysOpen() =
        recordedBlocking {
            val told = CompletableDeferred<OfferNotTaken>()
            offerServed { offer -> told.complete(offer.refuse(Status.Ok).fold({ fail("a 200 refused") }, { it })) }
            assertEquals(OfferNotTaken.NotAnErrorStatus(Status.Ok), told.await())
        }

    /** A field name that HTTP/3 forbids in a response (it must be lower case) is told as one that cannot be sent, and the offer is still open. */
    @Test
    fun anAnswerWithAFieldThatCannotBeSentIsNotTakenAndTheOfferStaysOpen() =
        recordedBlocking {
            val told = CompletableDeferred<OfferNotTaken>()
            offerServed { offer -> told.complete(offer.answeredWith("X-Not-Lowercase", "x")) }
            assertIs<OfferNotTaken.AnswerNotSendable>(told.await()).let { }
        }

    /** So is a field of an HTTP/1.1 connection: the client would refuse the whole answer for it (RFC 9114 section 4.2). */
    @Test
    fun anAnswerWithAFieldOfAnHttp11ConnectionIsNotTaken() =
        recordedBlocking {
            val told = CompletableDeferred<OfferNotTaken>()
            offerServed { offer -> told.complete(offer.answeredWith("transfer-encoding", "chunked")) }
            val why = assertIs<OfferNotTaken.AnswerNotSendable>(told.await())
            assertTrue("transfer-encoding" in why.violation.toString(), "$why")
        }

    private suspend fun WebTransportOffer.answeredWith(
        name: String,
        value: String,
    ): OfferNotTaken {
        val fields = FieldList(BufferFactory.managed()).also { it.add(FieldName(name), value) }
        return accept(WebTransportAnswer.Default.withHeaders(fields)) { }.fold({ fail("an unsendable answer") }, { it })
    }

    private suspend fun WebTransportSession.echo(word: String): String {
        val stream = openBidiStream()
        val out = text(word)
        stream.write(out)
        out.freeIfNeeded()
        return withTimeout(10.seconds) { stream.read { readString() } }.value()
    }

    @Test
    fun aServerThatRejectsTheConnectIsATypedConnectRejected() =
        recordedBlocking {
            echoServer(accepting = false) { port ->
                val failed = sessions.owner.connectWebTransport(engine, Url.Https("https://localhost:$port/wt"))
                val why = failed.fold({ fail("a rejected CONNECT made a session") }, { it })
                assertEquals(SessionNotOpened.Refused(Status.Forbidden), why)
            }
        }

    @Test
    fun severalSessionsOpenOnAConnectionTheAppHoldsAndEachEndsWithItsOwnOwner() =
        recordedBlocking {
            echoServer { port ->
                val url = Url.Https("https://localhost:$port/wt")
                connectHttp3(Quiche, url.origin, client, webTransport = WebTransportUse.On()) {
                    val held = webTransportEngine()
                    repeat(2) { round ->
                        assertEquals("echo:$round", connectWebTransport(held, url) { echo("$round") }.value())
                    }
                    val pinned =
                        WebTransportOptions.Default.withServerCertificateHashes(
                            listOf(CertificateHash.sha256(text("x".repeat(32))).getOrElse { fail("$it") }),
                        )
                    val refused = connectWebTransport(held, url, pinned) { }.fold({ fail("a pin that nothing checks was taken") }, { it })
                    assertEquals(SessionNotOpened.BadSetup.PinsAfterTheHandshake, refused)
                }.getOrElse { fail("no connection: $it") }
            }
        }

    @Test
    fun theProtocolTheServerChoseIsToldToBothSides() =
        recordedBlocking {
            val chosen = CompletableDeferred<WebTransportProtocol>()
            val failures = CompletableDeferred<OfferNotTaken>()
            servingHttp3(
                Quiche,
                tls = tls,
                quicOptions = client.forServer(),
                http3 = H3ServerSettings.Default.withWebTransport(WebTransportUse.On()),
                onWebTransport = { offer ->
                    assertEquals(listOf("a", "b"), offer.offeredProtocols)
                    assertEquals(WebTransportOrigin.Absent, offer.origin)
                    val other = offer.accept(WebTransportAnswer.Default.withProtocol("c")) { }.fold({ fail("not offered") }, { it })
                    failures.complete(other)
                    offer.accept(WebTransportAnswer.Default.withProtocol("b")) {
                        chosen.complete(protocol)
                        awaitEnd()
                    }
                    val again = offer.refuse().fold({ fail("answered twice") }, { it })
                    assertEquals(OfferNotTaken.AlreadyAnswered, again)
                },
                onRequest = { respond(h3Head(Status.NotFound)) },
            ) {
                val options = WebTransportOptions.Default.withProtocols(listOf("a", "b"))
                val ours = connectWebTransport(engine, Url.Https("https://localhost:$port/wt"), options) { protocol }.value()
                assertEquals<WebTransportProtocol>(WebTransportProtocol.Chosen("b"), ours)
                assertEquals(ours, chosen.await())
                assertEquals<OfferNotTaken>(OfferNotTaken.ProtocolNotOffered("c"), failures.await())
            }.getOrElse { fail("server not serving: $it") }
        }

    @Test
    fun anUnreachableServerIsASessionFailureNotAHang() =
        recordedBlocking {
            val failed =
                withTimeout(
                    30.seconds,
                ) {
                    // Nothing answers a QUIC dial to a closed UDP port: the connect's own bound ends it, here set short.
                    sessions.owner.connectWebTransport(
                        engine,
                        Url.Https("https://localhost:1/wt"),
                        config =
                            com.ditchoom.transport.TransportConfig.Default
                                .withConnectTimeout(1.seconds),
                    )
                }
            failed.fold({ fail("an unreachable server made a session") }, { it })
            Unit
        }

    @Test
    fun aDatagramSentOnTheSessionIsAcceptedOrTyped() =
        recordedBlocking {
            echoServer { port ->
                val session = sessions.connect("https://localhost:$port/wt", client)
                try {
                    val ping = text("ping")
                    session.datagrams.send(ping)
                    ping.freeIfNeeded()
                } finally {
                    session.close()
                }
            }
        }

    @Test
    fun aStreamTheServerOpensArrivesOnIncomingUniStreamsAndEndsAtItsFin() =
        recordedBlocking {
            val server: suspend (WebTransportServerSession) -> Unit = { session ->
                val stream = session.openUni().getOrElse { fail("no stream: $it") }
                stream.write(text("from-server"))
                stream.closeWrite()
            }
            echoServer(onSession = server) { port ->
                val session = sessions.connect("https://localhost:$port/wt", client)
                try {
                    val got = CompletableDeferred<Pair<String, End>>()
                    val accepting =
                        launch {
                            session.acceptUniEach { incoming ->
                                val text = incoming.read { readString() }.value()
                                got.complete(text to incoming.read { }.fold({ error("more bytes") }, { it as End }))
                            }
                        }
                    val (text, end) = withTimeout(10.seconds) { got.await() }
                    assertEquals("from-server", text)
                    assertEquals(End.PeerFinished, end)
                    accepting.cancel()
                } finally {
                    session.close()
                }
            }
        }

    /**
     * A read may need more in one piece than a frame of 16 KiB: it asked for all of it, or the block before it left that much unread. It waits
     * for the bytes.
     */
    @Test
    fun aReadWaitsForMoreInOnePieceThanSixteenKib() =
        recordedBlocking {
            val sent = 40 * 1024
            val rest = CompletableDeferred<Unit>()
            val server: suspend (WebTransportServerSession) -> Unit = { session ->
                val stream = session.openUni().getOrElse { fail("no stream: $it") }
                stream.write(text("a".repeat(sent / 2)))
                rest.await()
                stream.write(text("b".repeat(sent / 2)))
                stream.closeWrite()
            }
            echoServer(onSession = server) { port ->
                val session = sessions.connect("https://localhost:$port/wt", client)
                try {
                    val got = CompletableDeferred<Pair<Int, Int>>()
                    val accepting =
                        launch {
                            session.acceptUniEach { incoming ->
                                // The block takes nothing, so the next read needs one byte more than these.
                                val held = incoming.read(atLeast = sent / 2) { remaining }.value()
                                rest.complete(Unit)
                                got.complete(held to incoming.read { readString().length }.value())
                            }
                        }
                    val (held, all) = withTimeout(10.seconds) { got.await() }
                    assertEquals(sent / 2, held)
                    assertTrue(all > held, "read $all bytes after $held were left")
                    accepting.cancel()
                } finally {
                    session.close()
                }
            }
        }

    @Test
    fun aDatagramTheServerSendsArrivesOnTheDatagramsFlowWithItsBytes() =
        recordedBlocking {
            // The whole body is bounded, the server's end included: a stuck end fails here with the flight bundle, not at the run's outer kill.
            withTimeout(60.seconds) {
                echoServer(
                    onSession = { session ->
                        // Datagrams are unreliable: the server repeats until the client has read one.
                        kotlinx.coroutines.coroutineScope {
                            val sender =
                                launch {
                                    while (true) {
                                        val out = text("dgram")
                                        session.datagrams.send(out)
                                        out.freeIfNeeded()
                                        kotlinx.coroutines.delay(50)
                                    }
                                }
                            launch {
                                session.awaitEnd()
                                sender.cancel()
                            }
                        }
                    },
                ) { port ->
                    val session = sessions.connect("https://localhost:$port/wt", client)
                    try {
                        assertEquals(
                            "dgram",
                            withTimeout(
                                10.seconds,
                            ) {
                                (
                                    session.datagrams.receive {
                                        it.payload.readString()
                                    } as DatagramReceipt.Received
                                ).value
                            },
                        )
                    } finally {
                        session.close()
                    }
                }
            }
        }

    /** What either side finished is with the other when the session is over, whether its block returned or the app closed it. */
    @Test
    fun whatWasFinishedArrivesWholeBeforeTheSessionEnds() =
        recordedBlocking {
            val size = 300_000
            val atServer = Channel<Pair<Int, End>>(Channel.UNLIMITED)
            val server: suspend (WebTransportServerSession) -> Unit = { session ->
                session.acceptUniEach { arrival ->
                    var got = 0
                    val end = arrival.readEach { got += remaining.also { skip() } }
                    atServer.send(got to assertIs<End>(end))
                }
            }

            suspend fun WebTransportSession.sendWhole() {
                val stream = openUni().getOrElse { fail("no stream: $it") }
                val bytes = text("a".repeat(size))
                stream.write(bytes).value()
                bytes.freeIfNeeded()
                stream.closeWrite().value()
            }
            echoServer(onSession = server) { port ->
                val url = Url.Https("https://localhost:$port/wt")
                connectWebTransport(engine, url) { sendWhole() }.value()
                connectWebTransport(engine, url) {
                    sendWhole()
                    close(WebTransportAppErrorCode(7u), said("done")).let { }
                }.value()
                repeat(2) { assertEquals(size to End.PeerFinished, withTimeout(10.seconds) { atServer.receive() }) }
            }
            Unit
        }
}

private fun <T> Outcome<T, Failure>.value(): T = fold({ it }, { error("failed: $it") })
