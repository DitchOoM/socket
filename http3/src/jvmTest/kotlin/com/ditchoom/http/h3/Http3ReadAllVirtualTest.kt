@file:OptIn(InternalIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.overHttp3
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.readAll
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.Outcome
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
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * `body.readAll(limit) { }` over real quiche in virtual time: a body of several chunks is held whole for the block with the
 * stream still credited (the read reaches the end), and a body over the stated limit ends with [End.Overrun], not growth.
 */
class Http3ReadAllVirtualTest {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(Http3Alpn))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    private val size = 300_000

    @Test
    fun aBodyOfManyChunksIsHeldWholeForTheBlock() {
        val got = readWith(limit = 1.MiB).orReturn { error("a body within the limit failed: $it") }
        assertEquals(size, got)
    }

    @Test
    fun aBodyOverTheLimitEndsWithAnOverrunNotGrowth() {
        val failure = readWith(limit = 64.KiB).fold({ error("a body over the limit was read whole") }, { it })
        val overrun = assertIs<End.Overrun>(failure)
        assertEquals(Limit.MessageBytes, overrun.which)
        assertEquals(64.KiB.inWholeBytes, overrun.bound)
    }

    private fun readWith(limit: com.ditchoom.buffer.ByteCount): Outcome<Int, Failure> {
        var result: Outcome<Int, Failure>? = null
        VirtualPair.with(options, oneWay = 20.milliseconds, linkSeed = 3L) { pair ->
            noteCase(CaseId.Rfc(9114, "4.1", "a response body read whole by readAll, bounded by its limit"), 3L)
            val accepted = async { pair.accept() }
            pair.runUntil(within = 60.seconds) { accepted.isCompleted }
            val server = accepted.await().public()
            val client = pair.client.connection.public()
            val serving =
                launch {
                    server.serveHttp3(InThePairsSteps) {
                        val body = BufferFactory.deterministic().allocate(size.bytes)
                        repeat(size) { body.writeByte((it and 0x7F).toByte()) }
                        body.resetForRead()
                        respond(h3Head(Status(200), Fields.Empty), body)
                    }
                }
            var done = false
            launch {
                client.overHttp3 {
                    val response =
                        request(Http3Request(method = Method.Get, authority = Authority("localhost"), path = RequestTarget("/big")))
                    try {
                        result =
                            response.body.readAll(limit) { all ->
                                var seenBytes = 0
                                all.forEachRun { run -> seenBytes += run.remaining() }
                                assertEquals(seenBytes.toLong(), all.size.inWholeBytes)
                                val copy = all.contiguous()
                                assertTrue((0 until copy.remaining()).all { copy[it] == (it and 0x7F).toByte() })
                                seenBytes
                            }
                    } finally {
                        response.cancel()
                    }
                }
                done = true
            }
            pair.runUntil(within = 120.seconds) { done }
            serving.cancel()
        }
        return result ?: error("the read did not finish")
    }
}
