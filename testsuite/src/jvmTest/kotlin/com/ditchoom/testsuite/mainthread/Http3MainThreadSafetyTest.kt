package com.ditchoom.testsuite.mainthread

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.withHttp3Connection
import com.ditchoom.http.h3.server.withHttp3Server
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.transport.TransportConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/** An HTTP/3 server and a GET against it, both from the main-like thread, in a JVM that has never used QUIC. */
class Http3MainThreadSafetyTest {
    private val options =
        QuicOptions.Default.withPeerVerification(PeerVerification.Skipped).withIdleTimeout(IdleTimeout.After(10.seconds))
    private val transport = TransportConfig.Default.withBufferFactory(BufferFactory.deterministic())

    @Test
    fun serverAndRequest() =
        runOnMainLike {
            withHttp3Server(
                Quiche,
                port = 0,
                tlsConfig = QuicFixtures.tlsConfig(),
                quicOptions = options,
                connectionOptions = transport,
                onRequest = { response.send(204) },
            ) {
                assertOnMainLike("withHttp3Server bind")
                val status =
                    withHttp3Connection(Quiche, "localhost", port, options, transport.withConnectTimeout(10.seconds)) {
                        assertOnMainLike("withHttp3Connection")
                        val response = request(Http3Request(method = "GET", authority = "localhost", path = "/"))
                        assertOnMainLike("request")
                        try {
                            response.readFullBody().freeIfNeeded()
                            response.status
                        } finally {
                            response.close()
                        }
                    }.getOrElse { fail("not connected: $it") }
                assertEquals(204, status)
                assertOnMainLike("connection close")
            }.getOrElse { fail("not serving: $it") }
            assertOnMainLike("server close")
        }
}
