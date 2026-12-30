@file:OptIn(
    InternalQuicApi::class,
    ExperimentalSansIoApi::class,
    InternalIoApi::class,
    EngineApi::class,
    ExperimentalAtomicApi::class,
    InternalSocketApi::class,
)

package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Authority
import com.ditchoom.http.BodySent
import com.ditchoom.http.HttpUnfinished
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.RequestUnfinished
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.client.Http3GoAway
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.overHttp3
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.retainAll
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.quic.takenOnto
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * HTTP/3 on its owner, over real quiche on a virtual clock: a server's graceful end says GOAWAY twice (RFC 9114 §5.2) and lets the
 * requests in flight finish, a request past the second one is refused unprocessed, a cancelled upload resets its request with
 * `H3_REQUEST_CANCELLED`, and a close names the requests it left. Each test asserts what the PEER saw. The one round trip between
 * the two GOAWAYs is read on the config's clock, which the test moves by hand: the order is forced, never slept.
 */
class Http3OwnerVirtualTest {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(Http3Alpn))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    private fun chunk(text: String) =
        BufferFactory.deterministic().allocate(text.length.bytes).also {
            it.writeText(text, Utf8.Strict)
            it.resetForRead()
        }

    /** One server connection on an owner, serving "/slow" until the test releases it, and one client on it. */
    private class Drain(
        val pair: VirtualPair,
        val clock: ManualClock,
        val owner: ConnectionScope,
    ) {
        val connection = CompletableDeferred<Http3Connection>()
        val handlerStarted = CompletableDeferred<Unit>()
        val stuckStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val clientEnd = CompletableDeferred<Unit>()
        var handled = 0
        var slowStatus = -1
        var slowBody = ""
        var slowFailure: Http3TransportException? = null

        /** The client's connection, once its block runs. */
        val h3: Http3Connection get() = connection.getCompleted()
    }

    /**
     * Sets up the server and the client on [pair], runs [body], and cancels everything it started however [body] ends, so a failed
     * assertion fails the test instead of leaving a client block waiting for ever.
     */
    private suspend fun CoroutineScope.drained(
        pair: VirtualPair,
        body: suspend Drain.() -> Unit,
    ) {
        val clock = ManualClock()
        // The owner's ending work runs on the test's own loop, which the pair's passes step: the order of an end is the test's.
        val config = clock.config().withEndWork(currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher)
        val accepted = async { pair.accept() }
        pair.runUntil(within = 60.seconds) { accepted.isCompleted }
        val server = accepted.await().public()
        val client = pair.client.connection.public()
        val owner = ConnectionScope(this, config)
        owner.takenOnto(server, OnThrow.Cut)
        val drain = Drain(pair, clock, owner)
        val serving =
            launch {
                server.serveHttp3(config) {
                    drain.handled++
                    if (request.head.target.text == "/slow") {
                        drain.handlerStarted.complete(Unit)
                        drain.release.await()
                        respond(h3Head(Status(200), Fields.Empty), chunk("finished"))
                    } else if (request.head.target.text == "/stuck") {
                        drain.stuckStarted.complete(Unit)
                        awaitCancellation()
                    } else {
                        respond(h3Head(Status(200)))
                    }
                }
            }
        val requesting =
            launch {
                client.overHttp3(config) {
                    drain.connection.complete(this)
                    try {
                        val response =
                            request(Http3Request(method = Method.Get, authority = Authority("localhost"), path = RequestTarget("/slow")))
                        val full =
                            response.body
                                .retainAll(64.MiB)
                                .orReturn { throw AssertionError("body: $it") }
                                .use { it.contiguous() }
                        drain.slowStatus = response.status.code
                        drain.slowBody = full.readText(full.remaining())
                        full.freeIfNeeded()
                        response.close()
                    } catch (e: Http3TransportException) {
                        drain.slowFailure = e // a close that cuts the request: the test reads it
                    }
                    drain.clientEnd.await()
                }
            }
        try {
            drain.body()
        } finally {
            drain.clientEnd.complete(Unit)
            drain.release.complete(Unit)
            requesting.cancel()
            serving.cancel()
        }
    }

    @Test
    fun aServersEndSaysGoAwayTwiceWithARoundTripBetweenAndLetsTheRequestInFlightFinish() =
        VirtualPair.with(options, oneWay = 5.milliseconds) { pair ->
            drained(pair) {
                pair.runUntil(within = 30.seconds) { handlerStarted.isCompleted }
                val ending = async { owner.shutdown(Shutdown.Graceful(60.seconds)) }
                // The first GOAWAY names the largest id: it refuses nothing, and says the server is going.
                pair.runUntil(within = 30.seconds) { h3.goAway.value != Http3GoAway.NotReceived && clock.sleepingWithin(1.seconds) }
                assertEquals(goAwayOf((1L shl 62) - 4), h3.goAway.value, "the first GOAWAY names the largest client-initiated stream id")
                // The second waits a round trip on the config's clock, which has not moved: nothing more arrives however long the link runs.
                pair.runFor(2.seconds)
                assertEquals(goAwayOf((1L shl 62) - 4), h3.goAway.value, "the second GOAWAY waits for its round trip")
                clock.advance(10.seconds)
                pair.runUntil(within = 30.seconds) { h3.goAway.value == goAwayOf(4L) }
                assertEquals(goAwayOf(4L), h3.goAway.value, "the second GOAWAY names the first stream id the server did not see")
                // The request in flight is not cut: the server waits for it.
                pair.runFor(1.seconds)
                assertFalse(ending.isCompleted, "the end waits for the request in flight")
                assertEquals(-1, slowStatus)
                release.complete(Unit)
                pair.runUntil(within = 30.seconds) { slowStatus != -1 && ending.isCompleted }
                assertEquals(200, slowStatus)
                assertEquals("finished", slowBody, "the request in flight finished whole")
                assertEquals(ShutdownReport.Clean, ending.await(), "nothing was left")
            }
        }

    @Test
    fun aDrainSaysGoAwayTwiceLetsTheRequestInFlightFinishAndReportsTheStuckOneLimitReached() =
        VirtualPair.with(options, oneWay = 5.milliseconds) { pair ->
            drained(pair) {
                pair.runUntil(within = 30.seconds) { handlerStarted.isCompleted }
                val stuck =
                    async {
                        runCatching {
                            h3
                                .request(
                                    Http3Request(method = Method.Get, authority = Authority("localhost"), path = RequestTarget("/stuck")),
                                ).close()
                        }
                    }
                pair.runUntil(within = 30.seconds) { stuckStarted.isCompleted }
                // A rolling deploy's drain: opens are refused at once, and the connection's own graceful end follows, with its goodbye.
                val draining = async { owner.drain(over = 10.seconds, each = Shutdown.Graceful(60.seconds)) }
                pair.runUntil(within = 30.seconds) { h3.goAway.value != Http3GoAway.NotReceived && clock.sleepingWithin(1.seconds) }
                assertEquals(goAwayOf((1L shl 62) - 4), h3.goAway.value, "the first GOAWAY names the largest client-initiated stream id")
                assertEquals(ScopeEnd.Drained, owner.refusal()?.by, "the drain refuses opens")
                clock.advance(10.seconds)
                pair.runUntil(within = 30.seconds) { h3.goAway.value == goAwayOf(8L) }
                assertEquals(goAwayOf(8L), h3.goAway.value, "the second GOAWAY names the first stream id the server did not see")
                release.complete(Unit)
                pair.runUntil(within = 30.seconds) { slowStatus != -1 }
                assertEquals("finished", slowBody, "the request in flight finished whole")
                assertFalse(draining.isCompleted, "the stuck request still holds the drain")
                // The limit passes on the config's clock: what is left is cut and named.
                clock.advance(60.seconds)
                pair.runUntil(within = 30.seconds) { draining.isCompleted }
                val report = assertIs<ShutdownReport.Incomplete>(draining.await())
                val http3 = report.unfinished.filterIsInstance<HttpUnfinished>().single()
                assertEquals(UnfinishedWhy.LimitReached, http3.why)
                val left =
                    assertIs<RequestUnfinished.NotSent>(
                        http3.requests.single(),
                        "only the stuck request is left, and no byte of its response left",
                    )
                assertEquals(4L, left.id)
                stuck.cancel()
            }
        }

    @Test
    fun aRequestPastTheSecondGoAwayIsRefusedUnprocessedWithRequestRejected() =
        VirtualPair.with(options, oneWay = 5.milliseconds) { pair ->
            drained(pair) {
                pair.runUntil(within = 30.seconds) { handlerStarted.isCompleted }
                val ending = async { owner.shutdown(Shutdown.Graceful(60.seconds)) }
                pair.runUntil(within = 30.seconds) { h3.goAway.value != Http3GoAway.NotReceived && clock.sleepingWithin(1.seconds) }
                clock.advance(10.seconds)
                pair.runUntil(within = 30.seconds) { h3.goAway.value == goAwayOf(4L) }
                // A client that does not honour the GOAWAY (ours does): its request names stream 4, which the second GOAWAY refused.
                val head = H3Wire.headers(":method" to "GET", ":scheme" to "https", ":authority" to "localhost", ":path" to "/late")
                val bytes = BufferFactory.deterministic().allocate(head.size.bytes)
                for (b in head) bytes.writeByte(b.toByte())
                bytes.resetForRead()
                val late =
                    async {
                        val stream =
                            assertIs<StreamOpen.Opened<QuicStream>>(
                                pair.client.connection
                                    .public()
                                    .open(Deadline.UntilClosed),
                            ).stream
                        stream.send.seam
                            .write(bytes, SendEnd.Finish, Deadline.UntilClosed)
                            .let { }
                        stream.receive.seam.readNext(Deadline.UntilClosed)
                    }
                pair.runUntil(within = 30.seconds) { late.isCompleted }
                val reset = assertIs<ScopedRead.End.PeerReset>(late.await(), "the request is refused, not answered")
                assertEquals(Http3ErrorCode.REQUEST_REJECTED, reset.code.value, "the peer's typed refusal")
                bytes.freeIfNeeded()
                assertEquals(1, handled, "the refused request never ran")
                release.complete(Unit)
                pair.runUntil(within = 30.seconds) { ending.isCompleted }
                assertEquals(ShutdownReport.Clean, ending.await())
            }
        }

    @Test
    fun aGracefulEndThatReachesItsLimitNamesTheRequestThatDidNotFinish() =
        VirtualPair.with(options, oneWay = 5.milliseconds) { pair ->
            drained(pair) {
                pair.runUntil(within = 30.seconds) { handlerStarted.isCompleted }
                val ending = async { owner.shutdown(Shutdown.Graceful(5.seconds)) }
                pair.runUntil(within = 30.seconds) { h3.goAway.value != Http3GoAway.NotReceived && clock.sleepingWithin(1.seconds) }
                clock.advance(1.seconds)
                pair.runUntil(within = 30.seconds) { h3.goAway.value == goAwayOf(4L) }
                // The handler never answers: the limit passes, and the end is cut.
                clock.advance(10.seconds)
                pair.runUntil(within = 30.seconds) { ending.isCompleted }
                val report = assertIs<ShutdownReport.Incomplete>(ending.await())
                val http3 = report.unfinished.filterIsInstance<HttpUnfinished>().single()
                assertEquals(UnfinishedWhy.LimitReached, http3.why)
                val left =
                    assertIs<RequestUnfinished.NotSent>(http3.requests.single(), "no byte of the response left for the request in flight")
                assertEquals(0L, left.id)
            }
        }

    @Test
    fun anImmediateCloseNamesTheRequestsInFlightInItsReport() =
        VirtualPair.with(options, oneWay = 5.milliseconds) { pair ->
            drained(pair) {
                pair.runUntil(within = 30.seconds) { handlerStarted.isCompleted }
                val closing = async { h3.close(Shutdown.Immediate) }
                pair.runUntil(within = 30.seconds) { closing.isCompleted }
                val report = assertIs<ShutdownReport.Incomplete>(closing.await())
                val http3 = report.unfinished.filterIsInstance<HttpUnfinished>().single()
                val left =
                    assertIs<RequestUnfinished.SentNoAck>(
                        http3.requests.single(),
                        "the request went out and had no end: the peer may have acted on it",
                    )
                assertEquals(0L, left.id)
                assertSame(BodySent.Uncounted, left.bodySent)
            }
        }

    @Test
    fun aGracefulCloseWithNothingInFlightLeavesNothing() =
        VirtualPair.with(options, oneWay = 5.milliseconds) { pair ->
            drained(pair) {
                release.complete(Unit)
                pair.runUntil(within = 30.seconds) { slowStatus != -1 }
                val closing = async { h3.close(Shutdown.Graceful()) }
                pair.runUntil(within = 30.seconds) { closing.isCompleted }
                assertEquals(ShutdownReport.Clean, closing.await())
            }
        }

    @Test
    fun anUploadThatIsCancelledResetsTheRequestWithRequestCancelledNotAFin() =
        VirtualPair.with(options, oneWay = 5.milliseconds) { pair ->
            val accepted = async { pair.accept() }
            pair.runUntil(within = 60.seconds) { accepted.isCompleted }
            val server = accepted.await().public()
            val client = pair.client.connection.public()
            val serverSaw = CompletableDeferred<Throwable?>()
            val handlerStarted = CompletableDeferred<Unit>()
            val serving =
                launch {
                    server.serveHttp3 {
                        handlerStarted.complete(Unit)
                        serverSaw.complete(
                            runCatching {
                                request.body
                                    .retainAll(64.MiB)
                                    .orReturn { throw AssertionError("body: $it") }
                                    .use { it.contiguous() }
                                    .freeIfNeeded()
                            }.exceptionOrNull(),
                        )
                        respond(h3Head(Status.Ok))
                    }
                }
            val partWritten = CompletableDeferred<Unit>()
            val cancelNow = CompletableDeferred<Unit>()
            val uploadEnded = CompletableDeferred<Throwable?>()
            val requesting =
                launch {
                    client.overHttp3 {
                        // Only the upload is cancelled: the connection stays, so the reset is what the server sees.
                        val upload =
                            launch {
                                request(Method.Post, Authority("localhost"), RequestTarget("/up"), headers = Fields.Empty) {
                                    val part = chunk("half of an upl")
                                    write(part)
                                    part.freeIfNeeded()
                                    partWritten.complete(Unit)
                                    awaitCancellation()
                                }
                            }
                        cancelNow.await()
                        upload.cancel()
                        upload.join()
                        uploadEnded.complete(null)
                        awaitCancellation()
                    }
                }
            try {
                pair.runUntil(within = 30.seconds) { handlerStarted.isCompleted && partWritten.isCompleted }
                cancelNow.complete(Unit)
                pair.runUntil(within = 30.seconds) { serverSaw.isCompleted }
                val failed = assertIs<Http3StreamException>(serverSaw.await(), "a cancelled upload must not read as complete")
                val reset = assertIs<Http3Violation.StreamResetByPeer>(failed.violation)
                assertEquals(Http3ErrorCode.REQUEST_CANCELLED, reset.resetCode, "the server's typed end of the request")
                assertTrue(handlerStarted.isCompleted)
            } finally {
                requesting.cancel()
                serving.cancel()
            }
        }
}
