@file:OptIn(
    com.ditchoom.buffer.InternalBufferApi::class,
    com.ditchoom.http.ExperimentalHttpApi::class,
    com.ditchoom.http.InternalHttpApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
)

package com.ditchoom.http.h3

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.pool.forEachRunInPlace
import com.ditchoom.buffer.readText
import com.ditchoom.http.CallEvents
import com.ditchoom.http.ConnectionStanding
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.NeitherConnected
import com.ditchoom.http.Origin
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Silent
import com.ditchoom.http.SilentWait
import com.ditchoom.http.TlsDemand
import com.ditchoom.http.TlsNotPossible
import com.ditchoom.http.Unsupported
import com.ditchoom.http.Url
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpContent
import com.ditchoom.http.client.HttpSettingOutOfRange
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.Silence
import com.ditchoom.http.client.get
import com.ditchoom.http.client.httpClient
import com.ditchoom.http.client.post
import com.ditchoom.http.h3.client.H3
import com.ditchoom.http.h3.client.Http3Connector
import com.ditchoom.http.quic.withHttp3
import com.ditchoom.http.quic.withHttp3Only
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicStreamLimit
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.DialCheck
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.KeyPin
import com.ditchoom.transport.tls.KeyPins
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds

/**
 * The HTTP/3 connector and the pool's connection over real QUIC on loopback: [Http3Connector] dials a server, a call is begun through
 * [com.ditchoom.http.ClientConnection.begin] with request content pulled from a [MessageContent], the answer comes to the call's
 * events, a second call uses the same connection, and the connection drains. A platform subclasses it as it does [Http3LoopbackTestSuite].
 */
abstract class Http3LaneLoopbackTestSuite : Http3LoopbackHarness() {
    /** The settings of a client that takes the loopback server's certificate, over every version. */
    private val trusting = HttpSettings.Default.withTls(TlsConfig.Insecure)

    /** [clientQuicOptions] for such a client, whose settings say how the server is checked. */
    private val tunedOptions = clientQuicOptions.withCertificateCheck(CertificateCheck.Required.Default)

    /** What one call heard, whole: its status, its body text, and how it ended. */
    private class Heard : CallEvents {
        val last = CompletableDeferred<Failure>()
        var status = 0
        val body = StringBuilder()

        override fun started() = Unit

        override fun requestMoved() = Unit

        override fun requestLeft() = Unit

        override fun requestStopped(code: EndCode) = Unit

        override fun head(response: ReceivedHead) {
            if (response.status.code >= 200) status = response.status.code
        }

        override fun piece(content: ByteSegments) {
            content.forEachRunInPlace { run -> body.append(run.readText(run.remaining())) }
            content.close()
        }

        override fun ended(
            end: End,
            trailers: Fields,
        ) {
            last.complete(end)
        }

        override fun notProcessed(why: Failure) {
            last.complete(why)
        }
    }

    /** Request content that is [text], then its end: one piece from native memory (QUIC reads it in place), then `finish`. */
    private inner class Text(
        private val text: String,
    ) : MessageContent {
        private var step = 0

        override fun writeTo(out: com.ditchoom.http.ContentOutlet) {
            if (step == 0) {
                val buffer: PlatformBuffer = textBuffer(text)
                val segments = byteSegmentsOfChunk(buffer)
                if (out.piece(segments) == com.ditchoom.sansio.Put.Taken) step = 1 else segments.close()
            }
            if (step == 1 && out.finish(Fields.Empty) == com.ditchoom.sansio.Put.Taken) step = 2
        }
    }

    private fun head(
        method: Method,
        path: String,
        port: Int,
    ): RequestHead {
        val fields = FieldList(connectionOptions.bufferFactory)
        fields.add(FieldName("host"), "localhost:$port")
        return RequestHead(method, RequestTarget(path), HttpVersion.Http3, fields)
    }

    /**
     * `Versions.Http3First` on real loopback: the public client's one call is answered by the server over real QUIC (201), well inside the
     * head start, so TCP (where nothing listens) is never needed. The race's orders are forced on a FakeNetwork's clock in `Http3RaceOnFakeNetworkTest`.
     */
    @Test
    fun theClientsHttp3FirstCallIsAnsweredOverRealQuic() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val server =
                    Http3LoopbackServer(connectionOptions, diagnostics = diagnostics) {
                        Http3LoopbackServer.Response(201, body = "over quic")
                    }
                withLoopbackQuicServer(port = 0, tlsConfig = testTlsConfig(), quicOptions = serverQuicOptions) {
                    val serverJob = launch { connections { server.serve(this) } }
                    val owner = ConnectionScope(CoroutineScope(Job()), config = connectionOptions)
                    try {
                        val http = owner.httpClient(trusting.withHttp3(Quiche, tunedOptions))
                        val result = http.get("https://localhost:$port/x", Bodies.Discard)
                        assertEquals(201, assertIs<HttpResult.Success<*>>(result, "$result").status.code)
                    } finally {
                        serverJob.cancel()
                        owner.shutdown()
                    }
                }
            }
        }

    /**
     * A call that sees no head for its silence limit ends as `NoResponse(Silent(Head))` over real QUIC, and resets only its own stream:
     * the next call on the same connection is answered. The client reads time on a clock the test holds: it stands still until the
     * test moves it past the limit, so no machine's speed decides either call. (The `:http` tests hold the same row on every version.)
     */
    @OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)
    @Test
    fun aCallThatSeesNoHeadEndsSilentAndTheConnectionAnswersTheNext() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val asked = CompletableDeferred<Unit>()
                val server =
                    Http3LoopbackServer(connectionOptions, diagnostics = diagnostics) { request ->
                        if (request.path == "/stalls") {
                            asked.complete(Unit)
                            awaitCancellation()
                        }
                        Http3LoopbackServer.Response(200, body = "fine")
                    }
                withLoopbackQuicServer(port = 0, tlsConfig = testTlsConfig(), quicOptions = serverQuicOptions) {
                    val serverJob = launch { connections { server.serve(this) } }
                    val held = HeldClock()
                    val owner =
                        ConnectionScope(
                            CoroutineScope(Job()),
                            config = connectionOptions.withClocks(com.ditchoom.io.Clocks(held, kotlin.time.Clock.System)),
                        )
                    try {
                        val http =
                            owner.httpClient(
                                trusting
                                    .withHttp3Only(Quiche, tunedOptions)
                                    .withSilence(Silence.After.of(500.milliseconds)),
                            )
                        val silent = async { http.get("https://localhost:$port/stalls", Bodies.Discard) }
                        asked.await()
                        // The request is at the server and no head came: the limit passes on the held clock, and on no other.
                        held.advance(600.milliseconds)
                        val result = silent.await()
                        val why = assertIs<Silent>(assertIs<HttpResult.NoResponse>(result, "$result").why)
                        assertEquals(SilentWait.Head, why.wait)
                        val next = http.get("https://localhost:$port/ok", Bodies.Discard)
                        assertEquals(200, assertIs<HttpResult.Success<*>>(next, "$next").status.code)
                    } finally {
                        serverJob.cancel()
                        owner.shutdown()
                    }
                }
            }
        }

    /**
     * A dial check on the owner's config holds for HTTP/3 and for the TCP beside it: loopback is not public, so under
     * `Versions.Only(Http3)` the call is NotSent with the check's reason, and `Http3First` does not go round the check over TCP: both
     * dials name the refusal.
     */
    @Test
    fun aDialCheckRefusesTheAddressForHttp3AndHttp3FirstDoesNotGoRoundItOverTcp() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val server =
                    Http3LoopbackServer(connectionOptions, diagnostics = diagnostics) {
                        Http3LoopbackServer.Response(201, body = "must not be reached")
                    }
                withLoopbackQuicServer(port = 0, tlsConfig = testTlsConfig(), quicOptions = serverQuicOptions) {
                    val serverJob = launch { connections { server.serve(this) } }
                    val owner =
                        ConnectionScope(CoroutineScope(Job()), config = connectionOptions.withDialCheck(DialCheck.PublicAddressesOnly))
                    try {
                        val url = "https://127.0.0.1:$port/x"
                        val only =
                            owner
                                .httpClient(trusting.withHttp3Only(Quiche, tunedOptions))
                                .get(url, Bodies.Discard)
                        val refused = assertIs<HttpResult.NotSent>(only, "$only")
                        assertTrue("NotPublic" in refused.why.toString(), "the check's reason: ${refused.why}")

                        val first =
                            owner
                                .httpClient(trusting.withHttp3(Quiche, tunedOptions))
                                .get(url, Bodies.Discard)
                        val both = assertIs<NeitherConnected>(assertIs<HttpResult.NotSent>(first, "$first").why)
                        assertTrue("NotPublic" in both.http3.toString(), "HTTP/3 refused by the check: ${both.http3}")
                        assertTrue("NotPublic" in both.tcp.toString(), "TCP refused by the check, not dialled: ${both.tcp}")
                    } finally {
                        serverJob.cancel()
                        owner.shutdown()
                    }
                }
            }
        }

    @Test
    fun aCallThroughTheConnectorIsAnsweredAndTheNextUsesTheSameConnection() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val server =
                    Http3LoopbackServer(connectionOptions, diagnostics = diagnostics) { request ->
                        Http3LoopbackServer.Response(201, body = "${request.method} ${request.path} ${request.body}")
                    }
                withLoopbackQuicServer(port = 0, tlsConfig = testTlsConfig(), quicOptions = serverQuicOptions) {
                    val serverJob = launch { connections { server.serve(this) } }
                    val owner = ConnectionScope(CoroutineScope(Job()), config = connectionOptions)
                    try {
                        val connector = Http3Connector(owner, Quiche, clientQuicOptions)
                        assertEquals(HttpVersion.Http3, connector.version)
                        val connection =
                            connector
                                .connect(
                                    Origin.Https("localhost", port),
                                ).getOrElse { fail("HTTP/3 connector to localhost:$port: $it") }
                        assertEquals(ConnectionStanding.Open, connection.standing)

                        val first = Heard()
                        connection.begin(head(Method.Post, "/echo", port), Text("payload"), first)
                        assertEquals(End.PeerFinished, first.last.await())
                        assertEquals(201, first.status)
                        assertEquals("POST /echo payload", first.body.toString())

                        val second = Heard()
                        connection.begin(head(Method.Get, "/again", port), MessageContent.None, second)
                        assertEquals(End.PeerFinished, second.last.await())
                        assertEquals("GET /again ", second.body.toString())

                        connection.drain()
                        assertIs<ConnectionStanding.Ended>(connection.standing)
                    } finally {
                        serverJob.cancel()
                        owner.shutdown()
                    }
                }
            }
        }

    @Test
    fun aCleartextOriginIsNotSomethingHttp3Dials() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val owner = ConnectionScope(CoroutineScope(Job()), config = connectionOptions)
                try {
                    val connector = Http3Connector(owner, Quiche, clientQuicOptions)
                    val failure =
                        connector.connect(Origin.Http("localhost", 80)).fold({ fail("a cleartext origin was dialled") }, { it })
                    assertEquals(HttpVersion.Http3, assertIs<Unsupported>(failure).version)
                } finally {
                    owner.shutdown()
                }
            }
        }

    /**
     * A server that says GOAWAY with the id of the request it has and never answers it: the request was not processed (RFC 9114 section 5.2),
     * so the client sends it again on a connection of its own, and the caller has that answer. A POST too.
     */
    @Test
    fun aRequestTheGoAwayRefusesIsAnsweredByTheNextConnection() =
        runHttp3LoopbackTest {
            wrapTestBody {
                withLoopbackQuicServer(port = 0, tlsConfig = testTlsConfig(), quicOptions = serverQuicOptions) {
                    val asked = Channel<String>(Channel.UNLIMITED)
                    val served = AtomicInt(0)
                    val serverJob =
                        launch {
                            connections {
                                val goes = served.fetchAndAdd(1) % 2 == 0
                                lateinit var server: Http3LoopbackServer
                                server =
                                    Http3LoopbackServer(connectionOptions, diagnostics = diagnostics) { request ->
                                        asked.trySend("${request.method} ${request.body}")
                                        if (goes) {
                                            server.goAway(0)
                                            awaitCancellation()
                                        }
                                        Http3LoopbackServer.Response(200, body = "second")
                                    }
                                server.serve(this)
                            }
                        }
                    try {
                        for (sent in listOf("GET ", "POST order")) {
                            val owner = ConnectionScope(CoroutineScope(Job()), config = connectionOptions)
                            try {
                                val http = owner.httpClient(trusting.withHttp3Only(Quiche, tunedOptions))
                                val url = "https://localhost:$port/x"
                                val got =
                                    if (sent == "GET ") {
                                        http.get(url, Bodies.Text)
                                    } else {
                                        http.post(url, HttpContent.of(Bodies.PlainText, "order"), Bodies.Text)
                                    }
                                assertEquals("second", assertIs<HttpResult.Success<String>>(got, "$sent: $got").value)
                                assertEquals(listOf(sent, sent), listOf(asked.receive(), asked.receive()), "asked once of each connection")
                            } finally {
                                owner.shutdown()
                            }
                        }
                    } finally {
                        serverJob.cancel()
                    }
                }
            }
        }

    /** What `withTls` says holds over QUIC: with nothing checked, the server's own certificate is taken, though no system knows it. */
    @Test
    fun whatWithTlsSaysHoldsForHttp3() =
        answersOf(TestAuthorities.other.server()) { http, origin ->
            assertEquals(
                200,
                statusOf(
                    http(HttpSettings.Default.withTls(TlsConfig.Insecure).withHttp3Only(Quiche)).get(Url.Https(origin), Bodies.Discard),
                ),
            )
            // Whichever is said first, and for one origin alone.
            assertEquals(
                200,
                statusOf(
                    http(HttpSettings.Default.withHttp3Only(Quiche).withTls(TlsConfig.Insecure)).get(Url.Https(origin), Bodies.Discard),
                ),
            )
            val one = HttpSettings.Default.withHttp3Only(Quiche).withTls(origin, TlsConfig.Insecure)
            assertEquals(200, statusOf(http(one).get(Url.Https(origin), Bodies.Discard)))
            val strictHere = HttpSettings.Default.withTls(TlsConfig.Insecure).withTls(origin, TlsConfig.Default)
            assertIs<Untrusted>(
                assertIs<RequestNotSent.NoConnection>(
                    assertIs<HttpResult.NotSent>(http(strictHere.withHttp3Only(Quiche)).get(Url.Https(origin), Bodies.Discard)).why,
                ).why,
            )
        }

    /** The client shows no certificate over QUIC yet: the origin is not dialled over it, and the call says which setting asks for it. */
    @Test
    fun anOriginShownACertificateIsKeptOffHttp3() =
        answersOf(TestAuthorities.other.server()) { http, origin ->
            val shown = TlsConfig.Insecure.withClientIdentity(TestAuthorities.named.identity())
            val only = http(HttpSettings.Default.withTls(shown).withHttp3Only(Quiche)).get(Url.Https(origin), Bodies.Discard)
            assertEquals(TlsDemand.ClientCertificate, assertIs<TlsNotPossible>(assertIs<HttpResult.NotSent>(only).why).asked)
            // Nothing listens on TCP here: both ways are named.
            val first = http(HttpSettings.Default.withTls(shown).withHttp3(Quiche)).get(Url.Https(origin), Bodies.Discard)
            val neither = assertIs<NeitherConnected>(assertIs<HttpResult.NotSent>(first).why)
            assertEquals(TlsDemand.ClientCertificate, assertIs<TlsNotPossible>(neither.http3).asked)
        }

    /** One `withTls`, and HTTP/3 makes the whole of its check: roots of the app's own, any name, a key beside them, a key alone. */
    @Test
    fun everyCheckOfWithTlsIsMadeOverHttp3() =
        answersOf(TestAuthorities.other.server()) { http, origin ->
            suspend fun answerTo(check: CertificateCheck) =
                http(HttpSettings.Default.withTls(origin, TlsConfig.Default.withCertificateCheck(check)).withHttp3Only(Quiche))
                    .get(Url.Https(origin), Bodies.Discard)

            fun whyUntrusted(answer: HttpResult<*>) =
                assertIs<Untrusted>(assertIs<RequestNotSent.NoConnection>(assertIs<HttpResult.NotSent>(answer).why).why).why
            val chain = CertificateCheck.Required.Default.withRoots(TestAuthorities.other.trusted())
            val another = KeyPins.of(KeyPin.parse("sha256/" + "A".repeat(43) + "=").getOrElse { fail("$it") })
            assertEquals(200, statusOf(answerTo(chain)))
            assertEquals(200, statusOf(answerTo(chain.withHostnameCheck(HostnameCheck.Skipped))))
            assertIs<TrustFailure.Key>(whyUntrusted(answerTo(chain.withPins(another))))
            assertIs<TrustFailure.Key>(whyUntrusted(answerTo(CertificateCheck.PinnedKey.of(another))))
            assertIs<TrustFailure.Chain>(
                whyUntrusted(answerTo(CertificateCheck.Required.Default.withRoots(TestAuthorities.named.trusted()))),
            )
        }

    /** An origin limited to its own authority takes a server of that one, and of no other, whatever the rest of the client takes. */
    @Test
    fun anOriginLimitedToItsAuthorityTakesNoServerOfAnother() =
        answersOf(TestAuthorities.other.server()) { http, origin ->
            val rest = HttpSettings.Default.withTls(TlsConfig.Insecure).withHttp3(Quiche)

            fun limitedTo(authority: TestAuthorities.Authority) =
                rest.withTls(
                    origin,
                    TlsConfig.Default.withCertificateCheck(CertificateCheck.Required.Default.withRoots(authority.trusted())),
                )
            val own = http(limitedTo(TestAuthorities.other))
            // The second call goes on the connection of the first, which a call after it dialled.
            repeat(2) { assertEquals(200, statusOf(own.get(Url.Https(origin), Bodies.Discard))) }
            val refused =
                assertIs<NeitherConnected>(
                    assertIs<HttpResult.NotSent>(http(limitedTo(TestAuthorities.named)).get(Url.Https(origin), Bodies.Discard)).why,
                )
            assertIs<Untrusted>(assertIs<RequestNotSent.NoConnection>(refused.http3).why)
            // TCP is tried with the same check; nothing listens there.
            assertIs<RequestNotSent.NoConnection>(refused.tcp).let { }
            // The session the first client won under its own check, in the process's store, is not the second one's: it was refused above.
            assertEquals(200, statusOf(http(limitedTo(TestAuthorities.other)).get(Url.Https(origin), Bodies.Discard)))
        }

    /** Two words on how a server is checked cannot be said: the options that would be the second are refused where the settings are built. */
    @Test
    fun optionsWithACheckOfTheirOwnAreRefusedWhereTheSettingsAreBuilt() {
        val checking = QuicClientOptions.Default.withCertificateCheck(CertificateCheck.Skipped)
        assertFailsWith<HttpSettingOutOfRange> { HttpSettings.Default.withHttp3(Quiche, checking) }
        assertFailsWith<HttpSettingOutOfRange> { HttpSettings.Default.withHttp3Only(Quiche, checking) }
    }

    @Test
    fun optionsWithAClientIdentityAreRefusedWhereTheSettingsAreBuilt() {
        val presenting = QuicClientOptions.Default.withClientIdentity(TestAuthorities.named.identity())
        assertFailsWith<HttpSettingOutOfRange> { HttpSettings.Default.withHttp3(Quiche, presenting) }
        assertFailsWith<HttpSettingOutOfRange> { HttpSettings.Default.withHttp3Only(Quiche, presenting) }
    }

    /** Runs [ask] against a server of [tls] that answers 200 to everything: it makes clients of an owner that ends with it, and has the server's origin. */
    private fun answersOf(
        tls: QuicTlsConfig,
        ask: suspend (http: (HttpSettings) -> HttpClient, origin: Origin.Https) -> Unit,
    ) = runHttp3LoopbackTest {
        wrapTestBody {
            val server =
                Http3LoopbackServer(connectionOptions, diagnostics = diagnostics) { Http3LoopbackServer.Response(200, body = "fine") }
            withLoopbackQuicServer(port = 0, tlsConfig = tls, quicOptions = serverQuicOptions) {
                val serverJob = launch { connections { server.serve(this) } }
                val owner = ConnectionScope(CoroutineScope(Job()), config = connectionOptions)
                try {
                    ask({ owner.httpClient(it) }, Origin.Https("localhost", port))
                } finally {
                    serverJob.cancel()
                    owner.shutdown()
                }
            }
        }
    }

    private fun statusOf(result: HttpResult<*>): Int = assertIs<HttpResult.Success<*>>(result, "$result").status.code

    /** quiche's streams and connection, held to the rows the fakes are held to ([CancelledWaitContract]). */
    @Test
    fun aCancelledWaitOfQuicheEndsWithItsJobsOwnCancellation() =
        runHttp3LoopbackTest {
            wrapTestBody {
                val oneStream = serverQuicOptions.withIncomingStreams(IncomingStreams.Accept(bidirectional = QuicStreamLimit(1u)))
                withLoopbackQuicServer(port = 0, tlsConfig = testTlsConfig(), quicOptions = oneStream) {
                    val serverJob = launch { connections { awaitCancellation() } }
                    try {
                        val filler = BufferFactory.deterministic().allocate(FILLER_BYTES.bytes)
                        repeat(FILLER_BYTES) { filler.writeByte(0) }
                        filler.resetForRead()
                        connectQuic(Quiche, Dial("localhost", port), H3, clientQuicOptions, connectionOptions) {
                            val stream = open(Deadline.UntilClosed).getOrElse { fail("no stream: $it") }
                            coroutineScope {
                                CancelledWaitContract.aStreamsWaits(this, stream, filler)
                                CancelledWaitContract.aConnectionsWaits(this, this@connectQuic)
                            }
                        }.getOrElse { fail("not connected: $it") }
                        filler.freeIfNeeded()
                    } finally {
                        serverJob.cancel()
                    }
                }
            }
        }

    private companion object {
        const val FILLER_BYTES = 256 * 1024
    }
}
