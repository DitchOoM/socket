package consumer.smoke

import com.ditchoom.address.BindTo
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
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
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.sansio.Fields
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.TlsIdentity
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

/**
 * Behavioural smoke against the PUBLISHED artifacts: a real bindHttp3 and connectHttp3
 * over genuine QUIC on localhost (no external endpoint, no egress, deterministic). RUNNING this proves
 * the published JVM artifacts load their native lib (FFM on JDK21+ / JNI below), complete a QUIC
 * handshake, and round-trip an HTTP/3 request+response — none of which dependency resolution exercises.
 * This is the lane that would have caught the FFM-packaging and native-load classes of artifact bugs.
 */
@OptIn(com.ditchoom.http.ExperimentalHttpApi::class)
class LoopbackSmokeTest {
    private val serverOpts =
        QuicServerOptions.Default
            .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
    private val clientOpts =
        QuicClientOptions.Default
            .withCertificateCheck(
                CertificateCheck.Skipped,
            ).withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
    private val connOpts = TransportConfig.Default.withBufferFactory(BufferFactory.deterministic())
    private val tls =
        QuicTlsConfig.of(
            TlsIdentity.pem(
                BufferFactory.Default.wrap(File("testcerts/cert.crt").readBytes()),
                BufferFactory.Default.wrap(File("testcerts/cert.key").readBytes()),
            ),
        )

    @Test
    fun http3RequestResponse_loopback() =
        runTest(timeout = 60.seconds) {
            NativeAbortReport.install(nativeStderr)
            withContext(Dispatchers.Default) {
                bindHttp3(
                    Quiche,
                    BindTo.Ephemeral,
                    tls,
                    quicOptions = serverOpts,
                    config = connOpts,
                ) {
                    val server = this
                    coroutineScope {
                        launch { server.serve { phase("server answering a request"); respond(ResponseHead(Status(200), HttpVersion.Http3, Fields.Empty)) } }
                        phase("server bound on port $port")
                        delay(100)
                        val status =
                            connectHttp3(Quiche, Origin.Https("localhost", port), clientOpts, connOpts.withConnectTimeout(15.seconds)) {
                                phase("client connected")
                                val r =
                                    request(Http3Request(method = Method.Get, authority = Authority("localhost"), path = RequestTarget("/")))
                                phase("response headers read")
                                try {
                                    r.body
                                        .retainAll(
                                            64.MiB,
                                        ).orReturn { throw AssertionError("body: $it") }
                                        .use { it.contiguous() }
                                        .freeIfNeeded()
                                    phase("response body read")
                                    r.status.code
                                } finally {
                                    r.close()
                                }
                            }.getOrElse { fail("not connected: $it") }
                        phase("client closed")
                        assertEquals(200, status, "loopback HTTP/3 GET should return the server's 200")
                        println("[consumer-smoke] HTTP/3 loopback OK — status=$status from published artifacts")
                        server.stopAccepting()
                    }
                }.getOrElse { fail("not serving: $it") }
                phase("server closed")
            }
        }

    /**
     * Marks how far the loopback got on the process's own stderr, which reaches the build log even when the test JVM
     * dies at once: the test framework's captured output is sent to Gradle in batches and lost with the process.
     */
    private fun phase(name: String) = nativeStderr.println("[consumer-smoke phase] $name")

    private companion object {
        val nativeStderr = PrintStream(FileOutputStream(FileDescriptor.err), true)
    }
}
