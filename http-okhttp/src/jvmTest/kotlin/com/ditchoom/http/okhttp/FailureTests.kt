@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.okhttp

import com.ditchoom.http.Silent
import com.ditchoom.http.SilentWait
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.ChainVerdict
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.PlatformVerifyError
import com.ditchoom.transport.PresentedChain
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.TrustStoreUsed
import com.ditchoom.transport.Untrusted
import kotlinx.coroutines.CompletableDeferred
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.ProtocolException
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What an app catches: the exception OkHttp throws, and ours with the typed failure as its cause. */
class FailureTests {
    private val rigs = mutableListOf<Rig>()
    private val servers = mutableListOf<MockWebServer>()

    @AfterTest
    fun end() {
        rigs.forEach { it.close() }
        servers.forEach { it.close() }
    }

    private fun rig(handler: suspend com.ditchoom.http.h2.server.Http2ServerExchange.(Served) -> com.ditchoom.http.Responded) =
        Rig(handler = handler).also {
            rigs +=
                it
        }

    private fun threw(
        client: okhttp3.OkHttpClient,
        request: Request,
    ): Throwable = assertFailsWith<Throwable> { client.newCall(request).execute().use { it.body.string() } }

    private fun cause(e: Throwable): HttpCallFailure =
        assertNotNull(
            generateSequence(e) {
                it.cause
            }.filterIsInstance<HttpCallFailure>().firstOrNull(),
            "our failure is the cause of $e",
        )

    @Test
    fun aRefusedConnectionIsAConnectException() {
        val rig = rig { text("never") }
        val port = ServerSocket(0).use { it.localPort }
        val request = Request.Builder().url("http://127.0.0.1:$port/").build()
        val plain = threw(rig.plain, request)
        val adapted = threw(rig.adapted, request)
        assertIs<ConnectException>(plain)
        assertIs<ConnectException>(adapted)
        assertIs<HttpCallFailure.NotSent>(cause(adapted), "a refused connection never sent the request")
    }

    @Test
    fun anUnknownHostIsAnUnknownHostException() {
        val rig = rig { text("never") }
        val request = Request.Builder().url("http://no-such-host.invalid/").build()
        assertIs<UnknownHostException>(threw(rig.plain, request))
        val adapted = threw(rig.adapted, request)
        assertIs<UnknownHostException>(adapted)
        cause(adapted)
    }

    @Test
    fun aCertificateNobodyTrustsIsAnSSLHandshakeException() {
        val rig = rig { text("never") }
        val certificates =
            HandshakeCertificates
                .Builder()
                .heldCertificate(
                    HeldCertificate
                        .Builder()
                        .commonName("localhost")
                        .addSubjectAlternativeName("127.0.0.1")
                        .build(),
                ).build()
        val server = MockWebServer().also { servers += it }
        server.useHttps(certificates.sslSocketFactory())
        server.enqueue(MockResponse.Builder().body("secret").build())
        server.enqueue(MockResponse.Builder().body("secret").build())
        server.start()
        val request =
            Request
                .Builder()
                .url(
                    server
                        .url("/")
                        .newBuilder()
                        .host("127.0.0.1")
                        .build(),
                ).build()
        val plain = OkHttpClient()
        val first = threw(plain, request)
        assertIs<SSLHandshakeException>(first, "plain: $first ${first.cause}")
        val adapted = threw(plain.over(rig.http), request)
        assertIs<SSLHandshakeException>(adapted, "$adapted / ${cause(adapted).failure}")
        cause(adapted)
    }

    @Test
    fun aSilentServerIsASocketTimeoutOnTheReadTimeoutAndAnInterruptedIoOnTheCallTimeout() {
        val gate = CompletableDeferred<Unit>()
        val rig =
            rig {
                gate.await()
                text("late")
            }
        val request = Request.Builder().url(rig.url("/silent")).build()
        val reading = rig.pair { readTimeout(300, TimeUnit.MILLISECONDS) }
        assertIs<SocketTimeoutException>(threw(reading.first, request))
        val adapted = threw(reading.second, request)
        assertIs<SocketTimeoutException>(adapted)
        assertIs<Silent>(cause(adapted).failure)
        val calling = rig.pair { callTimeout(300, TimeUnit.MILLISECONDS) }
        val plain = threw(calling.first, request)
        val ours = threw(calling.second, request)
        assertIs<InterruptedIOException>(plain)
        assertIs<InterruptedIOException>(ours)
        assertEquals(plain.message, ours.message)
        gate.complete(Unit)
    }

    @Test
    fun theCallTimeoutAlsoEndsTheReadingOfAContentThatStops() {
        val gate = CompletableDeferred<Unit>()
        val rig =
            rig {
                respond(head(200, "content-type" to "text/plain")) {
                    write { writeBytes(ByteArray(10), 0, 10) }.let { }
                    gate.await()
                }
            }
        for (client in rig.pair { callTimeout(500, TimeUnit.MILLISECONDS) }.toList()) {
            val response = client.newCall(Request.Builder().url(rig.url("/stall")).build()).execute()
            val thrown = assertFailsWith<IOException> { response.body.bytes() }
            assertTrue(thrown is InterruptedIOException || thrown is SocketTimeoutException || thrown.message == "Canceled", "$thrown")
        }
        gate.complete(Unit)
    }

    // ── what the mapping says, for the failures a loopback server cannot make ────────────────────────────────────

    private fun mapped(why: com.ditchoom.outcome.Failure) = ioFailure(why, Sent.Maybe)

    private fun refusal(fault: ChainFault) =
        PeerCertificateRejection.ChainNotVerified(
            "example.com",
            ChainVerdict(fault, PlatformVerifyError.X509(0, "test")),
            TrustStoreUsed.SystemAnchors,
            PresentedChain.NotReported,
        )

    @Test
    fun aCertificateThatNamesAnotherHostIsUnverifiedAndAnUntrustedOneAHandshakeFailure() {
        val mismatch = mapped(Untrusted(TrustFailure.Chain(refusal(ChainFault.NameMismatch))))
        assertIs<SSLPeerUnverifiedException>(mismatch)
        assertIs<Untrusted>(cause(mismatch).failure)
        assertIs<SSLHandshakeException>(mapped(Untrusted(TrustFailure.Chain(refusal(ChainFault.UntrustedIssuer)))))
        assertIs<SSLHandshakeException>(mapped(Untrusted(TrustFailure.Chain(refusal(ChainFault.Expired)))))
        assertIs<SSLHandshakeException>(mapped(Untrusted(TrustFailure.Alerted(TlsAlert(48)))))
    }

    @Test
    fun silenceAndLossAndCutContentAreTheExceptionsOkHttpThrowsForThem() {
        assertIs<SocketTimeoutException>(mapped(Silent(SilentWait.Head, kotlin.time.Duration.parse("1s"))))
        assertIs<SocketTimeoutException>(mapped(End.Lost(LossKind.CallSilent)))
        assertIs<SocketException>(mapped(End.Lost(LossKind.NetworkGone)))
        assertIs<ProtocolException>(mapped(End.PeerFinished))
        assertEquals("Canceled", mapped(End.WeFinished).message)
    }
}
