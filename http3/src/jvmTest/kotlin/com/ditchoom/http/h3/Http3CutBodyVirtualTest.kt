@file:OptIn(InternalIoApi::class)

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
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Responded
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.overHttp3
import com.ditchoom.http.h3.server.h3Response
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.retainAll
import com.ditchoom.outcome.End
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.sansio.Fields
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A message body cut half way never looks complete to the peer, and the one request that failed ends only its own stream.
 * Over real quiche on a virtual clock, each test asserts what the PEER saw: its typed end of the stream, not our own state.
 */
class Http3CutBodyVirtualTest {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(Http3Alpn))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    private fun chunk(text: String) =
        BufferFactory.deterministic().allocate(text.length.bytes).also {
            it.writeText(text, Utf8.Strict)
            it.resetForRead()
        }

    /** What a client's read of a response body ended as. */
    private sealed interface BodyEnd {
        data class Complete(
            val text: String,
        ) : BodyEnd

        data class Failed(
            val error: Throwable,
        ) : BodyEnd
    }

    @Test
    fun aHandlerThatThrowsAfterAPartialBodyEndsTheResponseByResetNotByFin() = handlerEnds(throwing = true)

    @Test
    fun aHandlerThatIsCancelledAfterAPartialBodyEndsTheResponseByResetNotByFin() = handlerEnds(throwing = false)

    // The handler sends the head and a part of the body, then fails (or is cancelled): the client reads the body.
    private fun handlerEnds(throwing: Boolean) =
        VirtualPair.with(options, oneWay = 5.milliseconds) { pair ->
            val accepted = async { pair.accept() }
            pair.runUntil(within = 60.seconds) { accepted.isCompleted }
            val server = accepted.await().public()
            val client = pair.client.connection.public()
            val bug = IllegalStateException("the handler failed after a partial body")
            val partWritten = CompletableDeferred<Unit>()
            val fail = CompletableDeferred<Unit>()
            var reported: Throwable? = null
            var okServed = false
            val serving =
                launch {
                    server.serveHttp3(InThePairsSteps) {
                        if (request.head.target.text == "/ok") {
                            val answered = respond(h3Head(Status(200), Fields.Empty), chunk("fine"))
                            okServed = true
                            return@serveHttp3 answered
                        }
                        h3Response.sendHeaders(Status(200))
                        val part = chunk("half of a bo")
                        h3Response.writeBody(part, Duration.INFINITE)
                        part.freeIfNeeded()
                        partWritten.complete(Unit)
                        try {
                            fail.await()
                            if (throwing) throw bug
                            kotlinx.coroutines.awaitCancellation()
                        } catch (t: Throwable) {
                            reported = t
                            throw t
                        }
                    }
                }
            var end: BodyEnd? = null
            var headRead = false
            var second: String? = null
            val requesting =
                launch {
                    client.overHttp3 {
                        val response =
                            request(Http3Request(method = Method.Get, authority = Authority("localhost"), path = RequestTarget("/cut")))
                        headRead = true
                        end =
                            try {
                                val full =
                                    response.body
                                        .retainAll(
                                            64.MiB,
                                        ).orReturn { throw AssertionError("body: $it") }
                                        .use { it.contiguous() }
                                BodyEnd.Complete(full.readText(full.remaining()).also { full.freeIfNeeded() })
                            } catch (t: Throwable) {
                                BodyEnd.Failed(t)
                            } finally {
                                response.close()
                            }
                        val ok = request(Http3Request(method = Method.Get, authority = Authority("localhost"), path = RequestTarget("/ok")))
                        val full =
                            ok.body
                                .retainAll(64.MiB)
                                .orReturn { throw AssertionError("body: $it") }
                                .use { it.contiguous() }
                        second = full.readText(full.remaining())
                        full.freeIfNeeded()
                        ok.close()
                    }
                }
            try {
                // A reset discards what the reader has not taken: the client has the head before the handler fails.
                pair.runUntil(within = 30.seconds) { partWritten.isCompleted && headRead }
                if (throwing) {
                    fail.complete(Unit)
                } else {
                    serving.cancel()
                }
                pair.runUntil(within = 30.seconds) { end != null }
                val failed = assertIs<BodyEnd.Failed>(end, "a cut body must not read as complete: $end")
                val stream = assertIs<Http3StreamException>(failed.error)
                val reset = assertIs<Http3Violation.StreamResetByPeer>(stream.violation)
                val expected = if (throwing) Http3ErrorCode.INTERNAL_ERROR else Http3ErrorCode.REQUEST_CANCELLED
                assertEquals(expected, reset.resetCode, "the peer's typed end of the stream")
                if (throwing) {
                    assertSame(bug, reported, "the handler's own exception reaches the place that reports it")
                    pair.runUntil(within = 30.seconds) { second != null }
                    assertEquals("fine", second, "the other requests on the connection go on")
                    assertEquals(true, okServed)
                }
            } finally {
                requesting.cancel()
                serving.cancel()
                // The cancelled coroutines run their own cleanup only when the virtual clock lets them: until then a request being
                // opened still holds its section buffer, which the kit reads as a held buffer of a connection nobody closed.
                pair.runUntil(within = 30.seconds) { requesting.isCompleted && serving.isCompleted }
            }
        }

    @Test
    fun aRequestBodyThatThrowsResetsTheRequestAndTheServerSeesInternalErrorNotAFin() =
        VirtualPair.with(options, oneWay = 5.milliseconds) { pair ->
            val accepted = async { pair.accept() }
            pair.runUntil(within = 60.seconds) { accepted.isCompleted }
            val server = accepted.await().public()
            val client = pair.client.connection.public()
            val bug = IllegalStateException("the upload source failed")
            val serverSaw = CompletableDeferred<BodyEnd>()
            val responseRefusal = CompletableDeferred<Responded>()
            val handlerStarted = CompletableDeferred<Unit>()
            val cutNow = CompletableDeferred<Unit>()
            val serving =
                launch {
                    server.serveHttp3(InThePairsSteps) {
                        if (request.head.target.text == "/ok") {
                            return@serveHttp3 respond(h3Head(Status(200), Fields.Empty), chunk("fine"))
                        }
                        handlerStarted.complete(Unit)
                        val result =
                            try {
                                val full =
                                    request.body
                                        .retainAll(
                                            64.MiB,
                                        ).orReturn { throw AssertionError("body: $it") }
                                        .use { it.contiguous() }
                                BodyEnd.Complete(full.readText(full.remaining()).also { full.freeIfNeeded() })
                            } catch (t: Throwable) {
                                BodyEnd.Failed(t)
                            }
                        serverSaw.complete(result)
                        val answered = respond(h3Head(Status(200)))
                        responseRefusal.complete(answered)
                        answered
                    }
                }
            var callerGot: Throwable? = null
            var second: String? = null
            val requesting =
                launch {
                    client.overHttp3 {
                        callerGot =
                            runCatching {
                                request(Method.Post, Authority("localhost"), RequestTarget("/up"), headers = Fields.Empty) {
                                    val part = chunk("half of an upl")
                                    write(part)
                                    part.freeIfNeeded()
                                    cutNow.await()
                                    throw bug
                                }
                            }.exceptionOrNull()
                        val ok = request(Http3Request(method = Method.Get, authority = Authority("localhost"), path = RequestTarget("/ok")))
                        val full =
                            ok.body
                                .retainAll(64.MiB)
                                .orReturn { throw AssertionError("body: $it") }
                                .use { it.contiguous() }
                        second = full.readText(full.remaining())
                        full.freeIfNeeded()
                        ok.close()
                    }
                }
            try {
                // A reset discards what the reader has not taken: the handler is reading the upload before it is cut.
                pair.runUntil(within = 30.seconds) { handlerStarted.isCompleted }
                cutNow.complete(Unit)
                pair.runUntil(within = 30.seconds) { serverSaw.isCompleted }
                val failed = assertIs<BodyEnd.Failed>(serverSaw.await(), "a cut upload must not read as complete")
                val stream = assertIs<Http3StreamException>(failed.error)
                val reset = assertIs<Http3Violation.StreamResetByPeer>(stream.violation)
                assertEquals(Http3ErrorCode.INTERNAL_ERROR, reset.resetCode, "the server's typed end of the request")
                pair.runUntil(within = 30.seconds) { responseRefusal.isCompleted }
                val notSent = assertIs<Responded.NotSent>(responseRefusal.await(), "the response is not wanted")
                assertEquals(H3Code.InternalError, assertIs<End.PeerReset>(notSent.why).code, "the client's STOP_SENDING for the response")
                assertSame(bug, callerGot, "the caller gets its own exception")
                pair.runUntil(within = 30.seconds) { second != null }
                assertEquals("fine", second, "the other requests on the connection go on")
            } finally {
                requesting.cancel()
                serving.cancel()
            }
        }
}
