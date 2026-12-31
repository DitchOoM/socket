@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.writeText
import com.ditchoom.http.Status
import com.ditchoom.http.Url
import com.ditchoom.http.h3.h3Head
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.http.h3.servingHttp3
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.HeldDefault
import com.ditchoom.testshared.pathOf
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.webtransport.connectWebTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/** An HTTP/3 server accepts, and a WebTransport session on it echoes and ends, while `Dispatchers.Default` runs nothing ([HeldDefault]). */
class NothingWaitsForDefaultHttp3Test {
    private fun certPath(name: String): String {
        val url = this::class.java.classLoader.getResource("certs/$name") ?: error("Test cert not found: certs/$name")
        return java.io.File(url.toURI()).absolutePath
    }

    private val tls = QuicTlsConfig.of(pemIdentity(pathOf(certPath("cert.crt")), pathOf(certPath("cert.key"))))
    private val quic = QuicClientOptions.Default.withCertificateCheck(CertificateCheck.Skipped)

    @Test
    fun aServerAcceptsAndASessionEchoes() =
        HeldDefault.during {
            recordedBlocking {
                withTimeout(20.seconds) {
                    servingHttp3(
                        Quiche,
                        tls = tls,
                        quicOptions = quic.forServer(),
                        options = Http3ServerOptions.Default.withWebTransport(WebTransportUse.On()),
                        config = TransportConfig.Default.withWorkers(Dispatchers.IO),
                        onWebTransport = { offer ->
                            offer.accept {
                                acceptEach { stream ->
                                    val read = stream.read { readString() }.getOrElse { "$it" }
                                    stream.write { writeText("echo:$read") }.let { }
                                }
                            }
                        },
                        onRequest = { respond(h3Head(Status.NotFound)) },
                    ) {
                        val echoed =
                            connectWebTransport(
                                Http3WebTransport(Quiche, Http3WebTransportOptions.Default.withQuic(quic)),
                                Url.Https("https://localhost:${port.number}/"),
                            ) {
                                val stream = openBidiStream()
                                stream.write { writeText("hello") }.let { }
                                stream.read { readString() }.getOrElse { "$it" }
                            }.getOrElse { fail("no session: $it") }
                        assertEquals("echo:hello", echoed)
                    }.getOrElse { fail("server not serving: $it") }
                }
            }
        }
}
