package com.ditchoom.http.h3

import com.ditchoom.address.BindTo
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Authority
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.Http3Content
import com.ditchoom.http.h3.client.Http3Request
import com.ditchoom.http.h3.client.connectHttp3
import com.ditchoom.http.h3.server.bindHttp3
import com.ditchoom.leakkit.Reader
import com.ditchoom.leakkit.ReaderThrew
import com.ditchoom.leakkit.everyRunTest
import com.ditchoom.leakkit.noRunIsLostPerConnection
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testshared.pathOf
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import kotlin.test.Test

/** The rows of `:http`'s `EveryRunComesBackTest` over QUIC: each side's reader leaves a body in every way, and no run is lost for it. */
class Http3EveryRunComesBackTest {
    private val insecure = QuicClientOptions.Default.withCertificateCheck(CertificateCheck.Skipped)

    private val tls =
        checkNotNull(this::class.java.classLoader.getResource("certs/cert.crt"))
            .let { File(it.toURI()).parentFile }
            .let { QuicTlsConfig.of(pemIdentity(pathOf(File(it, "cert.crt").absolutePath), pathOf(File(it, "cert.key").absolutePath))) }

    private fun body() =
        BufferFactory.managed().allocate(LENGTH.bytes).also {
            it.writeText("0123456789".repeat(LENGTH / 10))
            it.resetForRead()
        }

    /** Connections of three requests: [server] reads each request's body, [client] each response's. */
    private suspend fun ConnectionScope.http3Bodies(
        server: Reader,
        client: Reader,
    ) {
        val listening =
            bindHttp3(Quiche, BindTo.Ephemeral, tls, quicOptions = insecure.forServer()).fold({ it }, { error("$it") })
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            listening.serve {
                server.read(request.body)
                respond(h3Head(Status.Ok), body())
            }
        }
        repeat(CONNECTIONS) {
            val connection = connectHttp3(Quiche, Origin.Https("localhost", listening.port.number), insecure).fold({ it }, { error("$it") })
            repeat(3) {
                try {
                    val response =
                        connection.request(
                            Http3Request(Method.Post, Authority("localhost"), RequestTarget("/x"), body = Http3Content.Bytes(body())),
                        )
                    try {
                        client.read(response.body)
                    } finally {
                        response.close()
                    }
                } catch (_: ReaderThrew) {
                    // The client's reader.
                } catch (_: Http3StreamException) {
                    // The server's reader threw, which reset the stream.
                }
            }
        }
    }

    @Test
    fun theServerHoweverItReadsTheRequest() =
        everyRunTest {
            for (r in Reader.entries) noRunIsLostPerConnection("h3 server $r", CONNECTIONS) { it.http3Bodies(r, Reader.LeavesIt) }
        }

    @Test
    fun theClientHoweverItReadsTheResponse() =
        everyRunTest {
            for (r in Reader.entries) noRunIsLostPerConnection("h3 client $r", CONNECTIONS) { it.http3Bodies(Reader.LeavesIt, r) }
        }

    private companion object {
        const val LENGTH = 400

        // More than the runs that the loops of both sides hold at one time and not at another (1 to 5 of a size).
        const val CONNECTIONS = 12
    }
}
