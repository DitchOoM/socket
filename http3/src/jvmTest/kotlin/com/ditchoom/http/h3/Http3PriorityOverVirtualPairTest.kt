@file:OptIn(InternalIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.Http3Response
import com.ditchoom.http.h3.client.overHttp3
import com.ditchoom.http.h3.server.h3Response
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.retainAll
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.Interleaving
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.StreamPriority
import com.ditchoom.quic.Urgency
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * RFC 9218 end to end: HTTP/3 over real quiche on one thread and one virtual clock (no wall clock is read). The server sends
 * every response's head at once and its body, [BODY_BYTES] of it, only when the test opens the gate, so every body starts
 * together and shares the connection; the order the bodies finish in is the order the server's scheduler chose, which the
 * request's Priority header and a later PRIORITY_UPDATE decide.
 */
class Http3PriorityOverVirtualPairTest {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(Http3Alpn))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    private fun priority(
        level: Int,
        interleaving: Interleaving,
    ): StreamPriority =
        StreamPriority.Default
            .withUrgency((Urgency.of(level) as Urgency.Made.Ok).urgency)
            .withInterleaving(interleaving)

    /**
     * Requests [paths] together, each as [open] says, waits until every response head has arrived, runs [afterHeads] (the
     * client's say, before any body byte is sent), then opens the server's gate; answers the paths in the order their bodies
     * finished.
     */
    private fun bodiesFinishing(
        paths: List<String>,
        open: suspend Http3Connection.(String) -> Http3Response,
        afterHeads: suspend (Map<String, Http3Response>, VirtualPair) -> Unit = { _, _ -> },
    ): List<String> {
        val finished = mutableListOf<String>()
        VirtualPair.with(options, oneWay = 20.milliseconds, linkSeed = 3L) { pair ->
            val accepted = async { pair.accept() }
            pair.runUntil(within = 60.seconds) { accepted.isCompleted }
            val server = accepted.await().public()
            val client = pair.client.connection.public()
            val bodyGate = CompletableDeferred<Unit>()
            val serving =
                launch {
                    server.serveHttp3(InThePairsSteps) {
                        h3Response.sendHeaders(Status(200))
                        bodyGate.await()
                        val body = BufferFactory.deterministic().allocate(BODY_BYTES.bytes)
                        repeat(BODY_BYTES / 8) { body.writeLong(0x0123456789ABCDEFL) }
                        body.resetForRead()
                        h3Response.writeBody(body, Duration.INFINITE)
                        h3Response.finish()
                    }
                }
            val responses = mutableMapOf<String, Http3Response>()
            val headsArrived = CompletableDeferred<Unit>()
            var done = false
            launch {
                client.overHttp3 {
                    coroutineScope {
                        val reading =
                            paths.map { path ->
                                launch {
                                    val response = open(path)
                                    responses[path] = response
                                    if (responses.size == paths.size) headsArrived.complete(Unit)
                                    headsArrived.await()
                                    bodyGate.await()
                                    try {
                                        response.body
                                            .retainAll(
                                                64.MiB,
                                            ).orReturn { throw AssertionError("body: $it") }
                                            .use { it.contiguous() }
                                        finished += path
                                    } finally {
                                        response.close()
                                    }
                                }
                            }
                        headsArrived.await()
                        afterHeads(responses, pair)
                        bodyGate.complete(Unit)
                        reading.forEach { it.join() }
                    }
                }
                done = true
            }
            pair.runUntil(within = 120.seconds) { done }
            serving.cancel()
        }
        return finished
    }

    private fun Http3Connection.getAs(
        path: String,
        priority: StreamPriority,
    ): suspend () -> Http3Response =
        {
            request(Http3Request(method = Method.Get, authority = Authority("localhost"), path = RequestTarget(path)), priority)
        }

    @Test
    fun aMoreUrgentResponseFinishesBeforeALessUrgentOneRequestedFirst() {
        val urgency = mapOf("/low" to 6, "/mid" to 3, "/high" to 0)
        val order =
            bodiesFinishing(listOf("/low", "/mid", "/high"), open = { path ->
                getAs(path, priority(urgency.getValue(path), Interleaving.WholeFirst))()
            })
        assertEquals(listOf("/high", "/mid", "/low"), order)
    }

    @Test
    fun withNoUpdateTheSameRequestsFinishInTheOrderTheyWereMade() {
        val order =
            bodiesFinishing(listOf("/first", "/second", "/promoted"), open = { path ->
                getAs(path, priority(4, Interleaving.Incremental))()
            })
        assertEquals("/first", order.first(), "the control run, with no PRIORITY_UPDATE: $order")
    }

    @Test
    fun aPriorityUpdateMovesALaterResponseAheadOfTheOnesInFront() {
        val order =
            bodiesFinishing(
                listOf("/first", "/second", "/promoted"),
                open = { path -> getAs(path, priority(4, Interleaving.Incremental))() },
                afterHeads = { responses, pair ->
                    // The client asks for the third to come first; the frame crosses the link and reaches the server before any body is sent.
                    responses.getValue("/promoted").reprioritize(priority(0, Interleaving.WholeFirst))
                    pair.runFor(200.milliseconds)
                },
            )
        assertEquals("/promoted", order.first(), "finish order $order")
    }

    private companion object {
        const val BODY_BYTES = 512 * 1024
    }
}
