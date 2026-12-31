@file:OptIn(InternalIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.overHttp3
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.retainAll
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.testkit.flight.noteCase
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * HTTP/3 over real quiche, client and server on one thread and one virtual clock ([VirtualPair], from
 * `:quic-quiche-testfixture`): the same L2 substrate the QUIC core's own tests run on, reached from the HTTP/3 module's
 * test source set. A round trip costs milliseconds of wall time whatever the link does, and a seed replays it.
 */
class Http3OverVirtualPairTest {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(Http3Alpn))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    @Test
    fun aGetRoundTripsOverRealQuicheInVirtualTime() = roundTrip(seed = 1L)

    @Test
    fun aGetRoundTripsOverALossyReorderingLink() = roundTrip(seed = 7L, lossy = true)

    private fun roundTrip(
        seed: Long,
        lossy: Boolean = false,
    ) = VirtualPair.with(
        options,
        oneWay = 20.milliseconds,
        linkSeed = seed,
        network = {
            if (lossy) {
                both {
                    delay(0.milliseconds, jitter = 10.milliseconds)
                    drop(probability = 0.03)
                    duplicate(probability = 0.03)
                }
            }
        },
    ) { pair ->
        noteCase(CaseId.Rfc(9114, "4.1", "a GET and its response over quiche in virtual time"), seed)
        val accepted = async { pair.accept() }
        pair.runUntil(within = 60.seconds) { accepted.isCompleted }
        val server = accepted.await().public()
        val client = pair.client.connection.public()
        val serving =
            launch {
                server.serveHttp3(InThePairsSteps) {
                    assertEquals("GET", request.head.method.token)
                    assertEquals("/hello", request.head.target.text)
                    val body = BufferFactory.deterministic().allocate(5.bytes)
                    body.writeText("hello", Utf8.Strict)
                    body.resetForRead()
                    respond(h3Head(Status(200), Fields.Empty), body)
                }
            }
        var status = -1
        var text = ""
        var done = false
        launch {
            client.overHttp3 {
                val response =
                    request(Http3Request(method = Method.Get, authority = Authority("localhost"), path = RequestTarget("/hello")))
                try {
                    val full =
                        response.body
                            .retainAll(64.MiB)
                            .orReturn { throw AssertionError("body: $it") }
                            .use { it.contiguous() }
                    text = full.readText(full.remaining())
                    status = response.status.code
                } finally {
                    response.close()
                }
            }
            done = true
        }
        pair.runUntil(within = 120.seconds) { done }
        serving.cancel()
        assertEquals(200, status)
        assertEquals("hello", text)
        assertTrue(pair.link.counts.sent > 0, "the request crossed the virtual link")
    }
}
