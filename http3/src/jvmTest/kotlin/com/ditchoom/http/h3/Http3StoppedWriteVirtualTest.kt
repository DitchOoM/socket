@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.use
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.overHttp3
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.io.write
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.sansio.Fields
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What the position of a buffer says after a write into an HTTP/3 answer that stopped part way: which frames of it went. */
class Http3StoppedWriteVirtualTest {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(Http3Alpn))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    /** The client reads nothing, so the write fills what the stream holds and waits; cancelled there, it stopped behind a whole frame. */
    @Test
    fun aWriteCancelledPartWayStopsBehindTheFramesThatWent() =
        VirtualPair.with(options, oneWay = 5.milliseconds) { pair ->
            val accepted = async { pair.accept() }
            pair.runUntil(within = 60.seconds) { accepted.isCompleted }
            val server = accepted.await().public()
            val client = pair.client.connection.public()
            val writing = CompletableDeferred<Unit>()
            val stop = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Pair<Int, Int>>()
            val serving =
                launch {
                    server.serveHttp3(InThePairsSteps) {
                        respond(h3Head(Status(200), Fields.Empty)) {
                            BufferFactory.deterministic().allocate(LONG).use { bytes ->
                                bytes.fill('a'.code.toByte())
                                bytes.resetForRead()
                                coroutineScope {
                                    val write = launch(start = CoroutineStart.UNDISPATCHED) { write(bytes).fold({ }, { }) }
                                    writing.complete(Unit)
                                    stop.await()
                                    write.cancelAndJoin()
                                }
                                stopped.complete(bytes.position() to bytes.limit())
                            }
                        }
                    }
                }
            val requesting =
                launch {
                    client.overHttp3 {
                        val response =
                            request(Http3Request(method = Method.Get, authority = Authority("localhost"), path = RequestTarget("/long")))
                        try {
                            awaitCancellation()
                        } finally {
                            response.close()
                        }
                    }
                }
            try {
                pair.runUntil(within = 30.seconds) { writing.isCompleted }
                stop.complete(Unit)
                pair.runUntil(within = 30.seconds) { stopped.isCompleted }
                val (position, limit) = stopped.await()
                assertEquals(LONG.inWholeBytes.toInt(), limit, "the limit is where it was")
                assertTrue(position in 1 until limit, "a part of the write went: $position of $limit")
                assertEquals(0, position % Http3StreamWriter.MAX_DATA_PIECE, "a frame goes whole or not at all: $position")
            } finally {
                requesting.cancel()
                serving.cancel()
                pair.runUntil(within = 30.seconds) { requesting.isCompleted && serving.isCompleted }
            }
        }

    private companion object {
        val LONG = 8.MiB
    }
}
