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
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.overHttp3
import com.ditchoom.http.h3.server.h3Response
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.retainAll
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.core.edge.End
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.sansio.Fields
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * HTTP/3 over real quiche on a virtual clock, with the link holding what one end sends so the other end receives the last bytes
 * of a body, the stream's FIN and the connection's close together, in one receive batch. A reader of that body gets all of it
 * and its end, whether it was already waiting when the batch came or began to read once the connection had ended.
 */
class Http3BodyAtCloseVirtualTest {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(Http3Alpn))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    private val text = "the last bytes of the body"

    private fun chunk() =
        BufferFactory.deterministic().allocate(text.length.bytes).also {
            it.writeText(text, Utf8.Strict)
            it.resetForRead()
        }

    @Test
    fun aRequestBodyAndFinInTheClosesBatchReachAReaderThatWasWaiting() = requestBody(parked = true)

    @Test
    fun aRequestBodyAndFinInTheClosesBatchReachAReaderThatBeginsAfterTheClose() = requestBody(parked = false)

    @Test
    fun aResponseBodyAndFinInTheClosesBatchReachAReaderThatWasWaiting() = responseBody(parked = true)

    @Test
    fun aResponseBodyAndFinInTheClosesBatchReachAReaderThatBeginsAfterTheClose() = responseBody(parked = false)

    // The client sends the body and its FIN and then closes the connection, all held at the link and released as one batch.
    private fun requestBody(parked: Boolean) =
        VirtualPair.with(options, oneWay = 5.milliseconds) { pair ->
            val accepted = async { pair.accept() }
            pair.runUntil(within = 60.seconds) { accepted.isCompleted }
            val server = accepted.await().public()
            val client = pair.client.connection.public()
            var handlerStarted = false
            var got: String? = null
            val bodyGate = CompletableDeferred<Unit>()
            val lateGate = CompletableDeferred<Unit>()
            var serverEnded = false
            val serving =
                launch {
                    server.serveHttp3(InThePairsSteps) {
                        handlerStarted = true
                        if (!parked) lateGate.await()
                        val body =
                            request.body
                                .retainAll(64.MiB)
                                .orReturn { throw AssertionError("body: $it") }
                                .use { it.contiguous() }
                        got = body.readText(body.remaining())
                        body.freeIfNeeded()
                        respond(h3Head(Status(200)))
                    }
                }
            val watching =
                launch {
                    server.awaitEnd()
                    serverEnded = true
                }
            val requesting =
                launch {
                    runCatching {
                        client.overHttp3 {
                            request(
                                Method.Post,
                                Authority("localhost"),
                                RequestTarget("/up"),
                                headers = Fields.Empty,
                                body = {
                                    bodyGate.await()
                                    val bytes = chunk()
                                    write(bytes)
                                    bytes.freeIfNeeded()
                                },
                            )
                        }
                    }
                }
            try {
                pair.runUntil(within = 30.seconds) { handlerStarted }
                pair.hold(End.Client)
                bodyGate.complete(Unit)
                // The body's DATA and the FIN are held at the link; then the connection's close joins them.
                pair.runUntil(within = 5.seconds) { pair.heldFrom(End.Client) >= 1 }
                pair.runFor(5.milliseconds)
                val closing = launch { client.abort(QuicAppErrorCode(0)) }
                pair.runFor(5.milliseconds)
                pair.release(End.Client)
                if (parked) {
                    pair.runUntil(within = 30.seconds) { got != null }
                } else {
                    pair.runUntil(within = 30.seconds) { serverEnded }
                    assertEquals(null, got, "no read was made before the connection ended")
                    lateGate.complete(Unit)
                    pair.runUntil(within = 30.seconds) { got != null }
                }
                assertEquals(text, got)
                closing.cancel()
            } finally {
                requesting.cancel()
                watching.cancel()
                serving.cancel()
            }
        }

    // The server sends the body and its FIN and then closes the connection, all held at the link and released as one batch.
    private fun responseBody(parked: Boolean) =
        VirtualPair.with(options, oneWay = 5.milliseconds) { pair ->
            val accepted = async { pair.accept() }
            pair.runUntil(within = 60.seconds) { accepted.isCompleted }
            val server = accepted.await().public()
            val client = pair.client.connection.public()
            var headSent = false
            var finished = false
            var got: String? = null
            val bodyGate = CompletableDeferred<Unit>()
            val lateGate = CompletableDeferred<Unit>()
            var clientEnded = false
            val serving =
                launch {
                    server.serveHttp3(InThePairsSteps) {
                        h3Response.sendHeaders(Status(200))
                        headSent = true
                        bodyGate.await()
                        val bytes = chunk()
                        h3Response.writeBody(bytes, Duration.INFINITE)
                        bytes.freeIfNeeded()
                        finished = true
                        h3Response.finish()
                    }
                }
            val watching =
                launch {
                    client.awaitEnd()
                    clientEnded = true
                }
            val requesting =
                launch {
                    runCatching {
                        client.overHttp3 {
                            val response =
                                request(
                                    com.ditchoom.http.h3.client
                                        .Http3Request(method = Method.Get, authority = Authority("localhost"), path = RequestTarget("/dl")),
                                )
                            if (!parked) lateGate.await()
                            val body =
                                response.body
                                    .retainAll(
                                        64.MiB,
                                    ).orReturn { throw AssertionError("body: $it") }
                                    .use { it.contiguous() }
                            got = body.readText(body.remaining())
                            body.freeIfNeeded()
                        }
                    }
                }
            try {
                pair.runUntil(within = 30.seconds) { headSent }
                // The client's head read is done; its body read is made (parked) or held back until the connection ended.
                pair.runFor(50.milliseconds)
                pair.hold(End.Server)
                bodyGate.complete(Unit)
                pair.runUntil(within = 5.seconds) { finished && pair.heldFrom(End.Server) >= 1 }
                pair.runFor(5.milliseconds)
                val closing = launch { server.abort(QuicAppErrorCode(0)) }
                pair.runFor(5.milliseconds)
                pair.release(End.Server)
                if (parked) {
                    pair.runUntil(within = 30.seconds) { got != null }
                } else {
                    pair.runUntil(within = 30.seconds) { clientEnded }
                    assertEquals(null, got, "no read was made before the connection ended")
                    lateGate.complete(Unit)
                    pair.runUntil(within = 30.seconds) { got != null }
                }
                assertEquals(text, got)
                closing.cancel()
            } finally {
                requesting.cancel()
                watching.cancel()
                serving.cancel()
            }
        }
}
