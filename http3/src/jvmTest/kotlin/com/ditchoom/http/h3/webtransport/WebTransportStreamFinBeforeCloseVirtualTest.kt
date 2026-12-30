@file:OptIn(InternalSocketApi::class, InternalIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.http.Authority
import com.ditchoom.http.Status
import com.ditchoom.http.h3.Http3Alpn
import com.ditchoom.http.h3.client.forHttp3Client
import com.ditchoom.http.h3.client.forHttp3Server
import com.ditchoom.http.h3.client.overHttp3
import com.ditchoom.http.h3.h3Head
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.io.Arrival
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.webtransport.WebTransportStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Real quiche on a virtual clock: a stream whose bytes and FIN reached a reader that waits, and whose session was closed in the
 * same pass, ends [End.PeerFinished] (draft-ietf-webtrans-http3 §6: the close does not undo what the stream
 * delivered; only a stream whose FIN has not arrived is cut). Both roles read: the client, and the server.
 */
class WebTransportStreamFinBeforeCloseVirtualTest {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(Http3Alpn))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    @Test
    fun theClientsReadParkedWhenTheServersBytesFinAndCloseCameTogetherEndsFinished() = run(clientReads = true)

    @Test
    fun theServersReadParkedWhenTheClientsBytesFinAndCloseCameTogetherEndsFinished() = run(clientReads = false)

    /** The reader opens or takes the stream and parks a read; then the other side writes "part" with its FIN and closes the session. */
    private fun run(clientReads: Boolean) =
        VirtualPair.with(
            options.forHttp3Client(WebTransportTransport.On),
            oneWay = 5.milliseconds,
            serverOptions = { it.forHttp3Server(WebTransportTransport.On) },
        ) { pair ->
            val accepted = async { pair.accept() }
            pair.runUntil(within = 60.seconds) { accepted.isCompleted }
            val server = accepted.await().public()
            val client = pair.client.connection.public()
            val readerParked = CompletableDeferred<Unit>()
            var bytes = 0
            var end: End? = null

            suspend fun WebTransportStream.readEnd() {
                // A read is out before the other side writes: it waits for the bytes.
                val reading =
                    async {
                        receive.readEach {
                            bytes += remaining
                            skip()
                        }
                    }
                readerParked.complete(Unit)
                end = reading.await()
            }

            suspend fun WebTransportStream.hi() {
                val hi = BufferFactory.deterministic().allocate(2.bytes)
                hi.writeByte(1)
                hi.writeByte(2)
                hi.resetForRead()
                write(hi)
                hi.freeIfNeeded()
            }

            suspend fun WebTransportStream.partThenFin() {
                val part = BufferFactory.deterministic().allocate(4.bytes)
                repeat(4) { part.writeByte(7) }
                part.resetForRead()
                write(part)
                send.closeWrite()
                part.freeIfNeeded()
            }

            val serving =
                launch {
                    server.serveHttp3(
                        options = Http3ServerOptions.Default.withWebTransport(WebTransportUse.On()),
                        onWebTransport = { offer ->
                            offer.accept {
                                val session = this
                                coroutineScope {
                                    acceptEach { arrival ->
                                        val stream = (arrival as Arrival.Confirmed).stream
                                        if (clientReads) {
                                            // Wait for the client's read to be out, then the bytes with FIN, then the close in the same pass.
                                            readerParked.await()
                                            stream.partThenFin()
                                            session.close()
                                        } else {
                                            stream.readEnd()
                                        }
                                    }
                                }
                            }
                        },
                        onRequest = { respond(h3Head(Status.NotFound)) },
                    )
                }
            val clientRun =
                launch {
                    client.overHttp3(webTransport = WebTransportUse.On()) {
                        val connected =
                            withSession(WebTransportRequest(Authority("localhost"), "/wt")) {
                                val session = this
                                val stream = assertIs<StreamOpen.Opened<WebTransportStream>>(open()).stream
                                stream.hi()
                                if (clientReads) {
                                    stream.readEnd()
                                } else {
                                    readerParked.await()
                                    stream.partThenFin()
                                    session.close()
                                }
                                session.awaitEnd()
                            }
                        connected.fold({ }, { error("no session: $it") })
                    }
                }
            try {
                pair.runUntil(within = 60.seconds) { end != null }
                assertEquals(if (clientReads) 4 else 6, bytes, "the stream's bytes were delivered (the server also reads the client's hi)")
                assertSame(End.PeerFinished, end, "the stream's FIN was in QUIC before the close was processed")
            } finally {
                clientRun.cancel()
                serving.cancel()
                endBoth(pair, client, server)
            }
        }
}
