package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.readText
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.webtransport.SessionDatagrams
import com.ditchoom.http.h3.webtransport.WebTransportConnect
import com.ditchoom.http.h3.webtransport.WebTransportLimits
import com.ditchoom.http.h3.webtransport.WebTransportRequest
import com.ditchoom.http.h3.webtransport.WebTransportStream
import com.ditchoom.http.h3.webtransport.WebTransportStreamOpen
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.http.h3.webtransport.read
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.receive
import com.ditchoom.io.retainAll
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.SendEnd
import com.ditchoom.testkit.scaled
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * The buffer factory is the application's choice, so every feature works with each kind: the platform default, a managed
 * (heap) one, the deterministic native one, and a pool the application built itself. One HTTP/3 request, one WebTransport
 * stream and one datagram run on each, both ends on that factory.
 */
abstract class Http3BufferFactoryMatrixSuite : Http3LoopbackHarness() {
    private class Kind(
        val name: String,
        val factory: () -> BufferFactory,
    )

    private val kinds =
        listOf(
            Kind("default") { BufferFactory.Default },
            Kind("managed") { BufferFactory.managed() },
            Kind("deterministic") { BufferFactory.deterministic() },
            Kind("own pool") { BufferPool(factory = BufferFactory.deterministic()) },
        )

    private val on = WebTransportUse.On(WebTransportLimits.Default.withSessions(4u))

    private fun each(body: suspend (TransportConfig) -> Unit) =
        runHttp3LoopbackTest {
            wrapTestBody {
                for (kind in kinds) {
                    try {
                        body(TransportConfig.Default.withBufferFactory(kind.factory()))
                    } catch (e: Throwable) {
                        throw AssertionError("buffer factory '${kind.name}': $e", e)
                    }
                }
            }
        }

    @Test
    fun anHttp3RequestWorksOnEachBufferFactory() =
        each { options ->
            val text =
                bindHttp3(
                    port = 0,
                    tlsConfig = testTlsConfig(),
                    quicOptions = serverQuicOptions,
                    connectionOptions = options,
                    onRequest = { respond(h3Head(Status.Ok), textBuffer("hello")) },
                ) {
                    connectHttp3("localhost", port.number, clientQuicOptions, options, 15.seconds.scaled) {
                        val response = request(Http3Request(Method.Get, Authority("localhost"), RequestTarget("/hello")))
                        try {
                            response.body
                                .retainAll(1.MiB)
                                .orReturn { fail("body: $it") }
                                .use { it.contiguous().let { b -> b.readText(b.remaining()).also { b.freeIfNeeded() } } }
                        } finally {
                            response.close()
                        }
                    }
                }
            assertEquals("hello", text)
        }

    @Test
    fun aWebTransportDatagramWorksOnEachBufferFactory() =
        each { options ->
            val streamEcho = CompletableDeferred<String>()
            bindHttp3(
                port = 0,
                tlsConfig = testTlsConfig(),
                quicOptions = serverQuicOptions,
                connectionOptions = options,
                webTransport = on,
                onWebTransport = { offer ->
                    offer.accept {
                        val queued = datagrams as SessionDatagrams.Queued
                        val text =
                            when (val got = queued.receive { it.payload.readString() }) {
                                is DatagramReceipt.Received -> got.value
                                is DatagramReceipt.Closed -> fail("no datagram: $got")
                            }
                        val pong = textBuffer("pong:$text")
                        try {
                            assertEquals(DatagramSend.Sent, datagrams.send(pong))
                        } finally {
                            pong.freeIfNeeded()
                        }
                        awaitEnd()
                    }
                },
                onRequest = { respond(h3Head(Status(404))) },
            ) {
                val connected =
                    connectHttp3(
                        "localhost",
                        port.number,
                        clientQuicOptions,
                        options,
                        15.seconds.scaled,
                        webTransport = on,
                    ) {
                        connectWebTransport(WebTransportRequest(authority = Authority("localhost"), path = "/wt")) {
                            val ping = textBuffer("ping")
                            try {
                                assertEquals(DatagramSend.Sent, datagrams.send(ping))
                            } finally {
                                ping.freeIfNeeded()
                            }
                            val queued = datagrams as SessionDatagrams.Queued
                            val pong =
                                withTimeout(5.seconds.scaled) {
                                    when (val got = queued.receive { it.payload.readString() }) {
                                        is DatagramReceipt.Received -> got.value
                                        is DatagramReceipt.Closed -> fail("no datagram: $got")
                                    }
                                }
                            streamEcho.complete(pong)
                        }
                    }
                assertIs<WebTransportConnect.Established<*>>(connected)
            }
            assertEquals("pong:ping", streamEcho.await())
        }

    @Test
    fun aWebTransportStreamWorksOnEachBufferFactory() =
        each { options ->
            val echoed = CompletableDeferred<String>()
            bindHttp3(
                port = 0,
                tlsConfig = testTlsConfig(),
                quicOptions = serverQuicOptions,
                connectionOptions = options,
                webTransport = on,
                onWebTransport = { offer ->
                    offer.accept {
                        handleStreams {
                            val stream = this as WebTransportStream
                            val read = stream.receive.read { readString() }.fold({ it }, { "" })
                            val reply = textBuffer("echo:$read")
                            try {
                                stream.send.write(reply, SendEnd.Finish)
                            } finally {
                                reply.freeIfNeeded()
                            }
                        }
                    }
                },
                onRequest = { respond(h3Head(Status(404))) },
            ) {
                val connected =
                    connectHttp3(
                        "localhost",
                        port.number,
                        clientQuicOptions,
                        options,
                        15.seconds.scaled,
                        webTransport = on,
                    ) {
                        connectWebTransport(WebTransportRequest(authority = Authority("localhost"), path = "/wt")) {
                            val stream = (openStream() as? WebTransportStreamOpen.Opened)?.stream ?: fail("no stream was opened")
                            val out = textBuffer("ping")
                            try {
                                stream.send.write(out, SendEnd.Finish)
                            } finally {
                                out.freeIfNeeded()
                            }
                            echoed.complete(withTimeout(5.seconds.scaled) { stream.receive.read { readString() }.fold({ it }, { "" }) })
                        }
                    }
                assertIs<WebTransportConnect.Established<*>>(connected)
            }
            assertEquals("echo:ping", echoed.await())
        }
}
