@file:OptIn(InternalIoApi::class)

package com.ditchoom.http.h3.server

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Responded
import com.ditchoom.http.Status
import com.ditchoom.http.h3.H3Wire
import com.ditchoom.http.h3.Http3Alpn
import com.ditchoom.http.h3.client.Http3GoAway
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.forHttp3Client
import com.ditchoom.http.h3.client.forHttp3Server
import com.ditchoom.http.h3.client.overHttp3
import com.ditchoom.http.h3.h3Head
import com.ditchoom.http.h3.webtransport.WebTransportLimits
import com.ditchoom.http.h3.webtransport.WebTransportRequest
import com.ditchoom.http.h3.webtransport.WebTransportTransport
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.http.h3.webtransport.withSession
import com.ditchoom.http.server.ServerWaits
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.quiche.core.edge.EdgeEnd
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.clocks
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.sansio.after
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.webtransport.WebTransportOffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Each of [ServerWaits] on an HTTP/3 server, the rows `ServerWaitRows` has for the other versions: over real quiche in virtual time ([VirtualPair]). The
 * client is a bare QUIC client that says HTTP/3 by hand, so that it can stop anywhere. QUIC's own idle timeout is an hour: no row ends by it.
 */
class Http3ServerWaitRowsTest {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(Http3Alpn))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(1.hours) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    /** No wait at all, so that a row sets the one it is about and nothing else can be what ended it. */
    private val none =
        ServerWaits.Default
            .withHead(Deadline.UntilClosed)
            .withContent(Deadline.UntilClosed)
            .withWrite(Deadline.UntilClosed)
            .withIdle(Deadline.UntilClosed)

    private enum class Takes { All, Nothing }

    /** One served connection: when things happened, counted from its start. */
    private inner class Served(
        val pair: VirtualPair,
        val scope: CoroutineScope,
        val client: QuicConnection,
    ) {
        private val began = pair.now()

        /** When the handler's reads or writes ended. */
        var handler: Duration? = null

        /** When the client's stream ended, by whatever. */
        var stream: Duration? = null

        fun at(): Duration = (pair.now() - began).nanoseconds

        fun ended(): Boolean = pair.client.connection.end() is EdgeEnd.Ended

        /** Opens a stream, says each of [parts] after its pause, and then takes what the server answers, or as [Takes] says nothing of it. */
        fun says(
            vararg parts: Pair<Duration, List<Int>>,
            takes: Takes = Takes.All,
        ) = scope.launch {
            val opened = client.open(Deadline.UntilClosed).getOrElse { fail("no stream: $it") }
            val clock = pair.clocks().monotonic
            for ((pause, part) in parts) {
                clock.sleepUntil(clock.now().after(pause))
                val bytes = BufferFactory.managed().allocate(part.size.bytes)
                part.forEach { bytes.writeByte(it.toByte()) }
                bytes.resetForRead()
                opened.send.seam
                    .write(bytes, SendEnd.More)
                    .let { }
            }
            if (takes == Takes.Nothing) awaitCancellation()
            opened.receive.readEach { skip() }.let { }
            stream = at()
        }

        suspend fun until(done: () -> Boolean) = pair.runUntil(within = 50.minutes, ready = VirtualPair.ReadyCoroutines.GoFirst) { done() }
    }

    private fun served(
        waits: ServerWaits,
        webTransport: WebTransportTransport = WebTransportTransport.Off,
        onOffer: suspend (WebTransportOffer) -> Unit = {},
        onRequest: suspend Http3ServerExchange.(Served) -> Responded = { respond(h3Head(Status.Ok)) },
        row: suspend Served.() -> Unit,
    ) = VirtualPair.with(
        options.forHttp3Client(webTransport),
        oneWay = 5.milliseconds,
        serverOptions = { it.forHttp3Server(webTransport) },
    ) { pair ->
        val accepted = async { pair.accept() }
        pair.runUntil(within = 60.seconds) { accepted.isCompleted }
        val server = accepted.await().public()
        val served = Served(pair, this, pair.client.connection.public())
        val steps = currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher
        val config =
            TransportConfig.Default
                .withClocks(pair.clocks())
                .withWorkers(steps)
                .withEndWork(steps)
        val use = if (webTransport == WebTransportTransport.On) WebTransportUse.On(WebTransportLimits.Default) else WebTransportUse.Off
        val serving =
            launch {
                server
                    .serveHttp3(
                        config,
                        waits = waits,
                        http3 = H3ServerSettings.Default.withWebTransport(use),
                        onWebTransport = onOffer,
                    ) { onRequest(served) }
                    .let { }
            }
        try {
            served.row()
            // What still waits ends with its connection, in the pair's own steps.
            launch { served.client.abort(QuicAppErrorCode(0)) }
            served.until { serving.isCompleted }
        } finally {
            serving.cancel()
            coroutineContext[kotlinx.coroutines.Job]?.children?.forEach { it.cancel() }
        }
    }

    private fun assertAfter(
        wait: Duration,
        since: Duration,
        ended: Duration?,
    ) {
        val waited = (ended ?: error("nothing ended")) - since
        assertTrue(waited in wait..wait + SLACK, "ended $waited after it began")
    }

    private val get = H3Wire.headers(":method" to "GET", ":scheme" to "https", ":authority" to "h", ":path" to "/")
    private val post = H3Wire.headers(":method" to "POST", ":scheme" to "https", ":authority" to "h", ":path" to "/")

    /** Its stream is reset and the connection goes on: another request is answered after it. */
    @Test
    fun aHeadIsWaitedForInAllFromItsStreamsStart() =
        served(none.withHead(WAIT), onRequest = { served ->
            respond(h3Head(Status.Ok)).also { served.handler = served.at() }
        }) {
            says(1.seconds to get.take(1), 10.seconds to get.drop(1).dropLast(1))
            until { stream != null }
            assertAfter(WAIT, 1.seconds, stream)
            says(Duration.ZERO to get)
            until { handler != null }
        }

    @Test
    fun contentIsWaitedForFromItsLastByte() =
        served(none.withContent(WAIT), onRequest = { served ->
            request.body.readEach { skip() }.let { }
            served.handler = served.at()
            respond(h3Head(Status.Ok))
        }) {
            says(Duration.ZERO to post, 15.seconds to H3Wire.data("x"), 15.seconds to H3Wire.data("x"), 15.seconds to H3Wire.data("x"))
            until { handler != null }
            assertAfter(WAIT, 45.seconds, handler)
        }

    private val fillsTheWindow: suspend Http3ServerExchange.(Served) -> Responded = { served ->
        respond(h3Head(Status.Ok)) {
            while (write { repeat(BLOCK) { writeByte(1) } }.fold({ true }, { false })) Unit
            served.handler = served.at()
        }
    }

    @Test
    fun aClientThatTakesNothingIsWaitedFor() =
        served(none.withWrite(WAIT), onRequest = fillsTheWindow) {
            says(Duration.ZERO to get, takes = Takes.Nothing)
            until { handler != null }
            assertAfter(WAIT, Duration.ZERO, handler)
        }

    @Test
    fun aConnectionWithNoRequestIsKeptForItsIdleWait() =
        served(none.withIdle(WAIT)) {
            until { ended() }
            assertAfter(WAIT, Duration.ZERO, at())
        }

    /** Its end is in order: the client hears GOAWAY, and the request before it had its whole answer. */
    @Test
    fun theIdleWaitBeginsWithTheEndOfTheLastRequest() =
        served(none.withIdle(WAIT), onRequest = { served ->
            val clock = served.pair.clocks().monotonic
            clock.sleepUntil(clock.now().after(60.seconds))
            respond(h3Head(Status.Ok)).also { served.handler = served.at() }
        }) {
            var status = 0
            var goodbye: Http3GoAway = Http3GoAway.NotReceived
            scope.launch {
                // swallowed-cause-ok: the connection's end throws into the block, and the row reads that end itself.
                runCatching {
                    client.overHttp3 {
                        launch { goAway.collect { goodbye = it } }
                        val answer = request(Http3Request(Method.Get, Authority("localhost"), RequestTarget("/")))
                        status = answer.status.code
                        answer.close()
                        awaitCancellation()
                    }
                }
            }
            until { ended() }
            assertEquals(200, status)
            assertTrue(goodbye != Http3GoAway.NotReceived, "the client heard GOAWAY")
            assertAfter(WAIT, handler ?: error("never answered"), at())
        }

    /** A session is a request that lasts: the connection that carries one is not idle, however quiet it is. */
    @Test
    fun aSessionKeepsItsConnection() {
        val accepted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        served(
            none.withIdle(WAIT),
            WebTransportTransport.On,
            onOffer = { offer ->
                offer
                    .accept {
                        accepted.complete(Unit)
                        release.await()
                    }.let { }
            },
        ) {
            scope.launch {
                // swallowed-cause-ok: the connection's end throws into the block, and the row reads that end itself.
                runCatching {
                    client.overHttp3(webTransport = WebTransportUse.On(WebTransportLimits.Default)) {
                        withSession(WebTransportRequest(Authority("localhost"), "/wt")) { awaitEnd().let { } }.let { }
                        awaitCancellation()
                    }
                }
            }
            until { accepted.isCompleted }
            pair.runFor(10.minutes)
            assertFalse(ended(), "a session is on it")
            val over = at()
            release.complete(Unit)
            until { ended() }
            assertAfter(WAIT, over, at())
        }
    }

    @Test
    fun aServerToldToWaitForGoodDoes() =
        served(none, onRequest = { served ->
            if (request.head.method == Method.Get) {
                fillsTheWindow(served)
            } else {
                request.body.readEach { skip() }.let { }
                served.handler = served.at()
                respond(h3Head(Status.Ok))
            }
        }) {
            says(Duration.ZERO to get.dropLast(1))
            says(Duration.ZERO to get, takes = Takes.Nothing)
            says(Duration.ZERO to post)
            pair.runFor(30.minutes)
            assertFalse(ended() || stream != null || handler != null, "ended: ${ended()}, stream: $stream, handler: $handler")
        }

    @Test
    fun aConnectionAtRestIsKeptForGoodWhenToldSo() =
        served(none) {
            pair.runFor(30.minutes)
            assertFalse(ended())
        }

    private companion object {
        val WAIT = 20.seconds
        const val BLOCK = 16 * 1024

        /** Round trips, and the steps the pair takes. */
        val SLACK = 1.seconds
    }
}
