
package com.ditchoom.testsuite.mainthread

import com.ditchoom.address.BindTo
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.http.Authority
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.connectHttp3
import com.ditchoom.http.h3.server.bindHttp3
import com.ditchoom.io.retainAll
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.sansio.Fields
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/** An HTTP/3 server and a GET against it, both from the main-like thread, in a JVM that has never used QUIC. */
class Http3MainThreadSafetyTest {
    private val options =
        QuicClientOptions.Default
            .withCertificateCheck(
                CertificateCheck.Skipped,
            ).withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
    private val transport = TransportConfig.Default.withBufferFactory(BufferFactory.deterministic())

    /** Read from its files here, on the test's own thread: only what the app does is under watch. */
    private val tls = QuicFixtures.tlsConfig()

    @Test
    fun serverAndRequest() =
        runOnMainLike {
            bindHttp3(
                Quiche,
                BindTo.Ephemeral,
                tls,
                quicOptions = options.forServer(),
                config = transport,
            ) {
                val server = this
                coroutineScope {
                    launch { server.serve { respond(ResponseHead(Status(204), HttpVersion.Http3, Fields.Empty)) } }
                    assertOnMainLike("bindHttp3 bind")
                    val status =
                        connectHttp3(Quiche, Origin.Https("localhost", port), options, transport.withConnectTimeout(10.seconds)) {
                            assertOnMainLike("connectHttp3")
                            val response =
                                request(Http3Request(method = Method.Get, authority = Authority("localhost"), path = RequestTarget("/")))
                            assertOnMainLike("request")
                            try {
                                response.body
                                    .retainAll(64.MiB)
                                    .orReturn { throw AssertionError("body: $it") }
                                    .use { it.contiguous() }
                                    .freeIfNeeded()
                                response.status.code
                            } finally {
                                response.close()
                            }
                        }.getOrElse { fail("not connected: $it") }
                    assertEquals(204, status)
                    assertOnMainLike("connection close")
                    server.stopAccepting()
                }
            }.getOrElse { fail("not serving: $it") }
            assertOnMainLike("server close")
        }
}
