@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.address.BindTo
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
import com.ditchoom.http.Url
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.connectHttp3
import com.ditchoom.http.h3.server.BoundHttp3
import com.ditchoom.http.h3.server.NoneEarly
import com.ditchoom.http.h3.server.bindHttp3
import com.ditchoom.http.h3.webtransport.Http3WebTransport
import com.ditchoom.http.h3.webtransport.Http3WebTransportOptions
import com.ditchoom.http.server.EarlyRequests
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.sansio.Observer
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.pathOf
import com.ditchoom.transport.Scopes
import com.ditchoom.transport.ServerNeverServed
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.webtransport.SessionNotOpened
import com.ditchoom.webtransport.connectWebTransport
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** `bindHttp3(…) { serve { … } }` over real QUIC on loopback. */
class Http3ServeTest {
    private val tls = QuicTlsConfig.of(pemIdentity(certificate("cert.crt"), certificate("cert.key")))
    private val quic = QuicClientOptions.Default.withCertificateCheck(CertificateCheck.Skipped)
    private val webTransport = Http3WebTransport(Quiche, Http3WebTransportOptions.Default.withQuic(quic))

    private fun certificate(name: String) =
        pathOf(
            java.io
                .File(
                    this::class.java.classLoader
                        .getResource("certs/$name")!!
                        .toURI(),
                ).absolutePath,
        )

    @Test
    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun aClientThatCameBeforeServeIsAnsweredOnTheConfigsWorkers() =
        newSingleThreadContext("h3-serve-workers").use { workers ->
            recordedBlocking<Unit> {
                withTimeout(20.seconds) {
                    val test = this
                    val threads = CopyOnWriteArrayList<String>()
                    bindHttp3(
                        Quiche,
                        BindTo.Ephemeral,
                        tls,
                        quicOptions = quic.forServer(),
                        config = TransportConfig.Default.withWorkers(workers),
                    ) {
                        val server = this
                        val port = server.port.number
                        val asked = test.async { connected(port) { get() } }
                        // The handshake completes, and its request is sent, with nobody serving.
                        connected(port) { }
                        assertTrue(!asked.isCompleted, "it waits")
                        val serving =
                            test.launch {
                                server.serve {
                                    threads += Thread.currentThread().name
                                    respond(Status.NoContent)
                                }
                            }
                        assertEquals(204, asked.await())
                        server.stopAccepting()
                        serving.cancel()
                    }.getOrElse { error("$it") }
                    assertTrue(threads.single().startsWith("h3-serve-workers"), "ran on $threads")
                }
            }
        }

    @Test
    fun aServeWithOnWebTransportOffersItAndOneWithoutDoesNot() =
        recordedBlocking {
            withTimeout(20.seconds) {
                assertEquals("opened", session(offering = true))
                assertIs<SessionNotOpened>(session(offering = false)).let { }
            }
        }

    private suspend fun kotlinx.coroutines.CoroutineScope.session(offering: Boolean): Any {
        val test = this
        return bindHttp3(Quiche, BindTo.Ephemeral, tls, quicOptions = quic.forServer()) {
            val server = this
            val serving =
                test.launch {
                    if (offering) {
                        server.serve(onWebTransport = { offer -> offer.accept { awaitEnd() }.fold({ }, { }) }) { respond(Status.NotFound) }
                    } else {
                        server.serve { respond(Status.NotFound) }
                    }
                }
            connectWebTransport(webTransport, Url.Https("https://localhost:${server.port.number}/")) { "opened" }
                .fold({ it }, { it })
                .also {
                    server.stopAccepting()
                    serving.cancel()
                }
        }.getOrElse { error("$it") }
    }

    @Test
    fun aServerWhoseBlockForgotServeIsTold() =
        recordedBlocking {
            val told = CopyOnWriteArrayList<Int>()
            val config = TransportConfig.Default.observe(Scopes.Warning, Observer { if (it is ServerNeverServed) told += it.port })
            val port = bindHttp3(Quiche, BindTo.Ephemeral, tls, config = config) { port.number }.getOrElse { error("$it") }
            withTimeout(10.seconds) { while (told.isEmpty()) yield() }
            assertEquals(listOf(port), told.toList())
        }

    @Test
    fun aServerBoundWithoutEarlyRequestsHoldsEveryEarlyRequestAndOneBoundWithThemRunsTheirs() =
        recordedBlocking {
            val held =
                bindHttp3(Quiche, BindTo.Ephemeral, tls, quicOptions = quic.forServer()) {
                    (this as BoundHttp3).early
                }.getOrElse { error("$it") }
            assertSame(NoneEarly, held)
            val early = EarlyRequests.SafeMethods
            val given =
                bindHttp3(Quiche, BindTo.Ephemeral, tls, early, quicOptions = quic.forServer()) { (this as BoundHttp3).early }
                    .getOrElse { error("$it") }
            assertSame(early, given)
        }

    private suspend fun <R> connected(
        port: Int,
        block: suspend com.ditchoom.http.h3.client.Http3Connection.() -> R,
    ): R = connectHttp3(Quiche, Origin.Https("localhost", port), quic) { block() }.getOrElse { error("$it") }

    private suspend fun com.ditchoom.http.h3.client.Http3Connection.get(): Int {
        val response = request(Http3Request(Method.Get, Authority("localhost"), RequestTarget("/")))
        return response.status.code.also { response.close() }
    }
}
