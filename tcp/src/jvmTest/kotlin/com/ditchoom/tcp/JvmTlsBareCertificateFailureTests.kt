@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.io.Clocks
import com.ditchoom.outcome.FailureKind
import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.assertFailsWithFailure
import kotlinx.coroutines.runBlocking
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Conscrypt lets the trust manager's verdict out of `SSLEngine.unwrap` as a bare [CertificateException], not wrapped in an
 * `SSLHandshakeException`. It is still a refused chain: a [ServerCertificateRejectedException], as on JSSE.
 */
class JvmTlsBareCertificateFailureTests {
    @Test
    fun aBareCertificateExceptionIsAChainRejection() =
        refusedBy(CertificateException(CertPathValidatorException("Trust anchor for certification path not found.")))

    @Test
    fun aBareCertPathValidatorExceptionIsAChainRejection() =
        refusedBy(CertPathValidatorException("Trust anchor for certification path not found."))

    private fun refusedBy(failure: Exception) =
        runBlocking {
            val client =
                JvmTlsHandler(
                    config = TlsConfig.Default,
                    side = TlsSide.Client(Host("bench.test"), Port(443)),
                    rawRead = { _, _ -> 0 },
                    rawWrite = { _, _ -> 0 },
                    engineFor = { RefusingEngine(failure) },
                    clock = Clocks.System.monotonic,
                    answerWithin = Duration.INFINITE,
                )
            val refused = assertFailsWithFailure<TransportFailure.Tls.ServerCertificateRejected> { client.handshake(10.seconds) }
            val chain = assertIs<PeerCertificateRejection.ChainNotVerified>(refused.rejection, "${refused.rejection}")
            assertEquals(ChainFault.UntrustedIssuer, chain.verdict.fault, chain.description)
            assertEquals<FailureKind>(FailureKind.notSecure, refused.kind)
        }

    /** An engine that is mid-handshake and throws [failure] from the first unwrap, as Conscrypt does. */
    private class RefusingEngine(
        private val failure: Exception,
    ) : SSLEngine() {
        override fun wrap(
            srcs: Array<out ByteBuffer>,
            offset: Int,
            length: Int,
            dst: ByteBuffer,
        ): SSLEngineResult = error("not written here")

        override fun unwrap(
            src: ByteBuffer,
            dsts: Array<out ByteBuffer>,
            offset: Int,
            length: Int,
        ): SSLEngineResult = throw failure

        override fun getSession(): SSLSession =
            Proxy.newProxyInstance(SSLSession::class.java.classLoader, arrayOf(SSLSession::class.java)) { _, method, _ ->
                when (method.name) {
                    "getPacketBufferSize", "getApplicationBufferSize" -> 16_709
                    else -> error("${method.name} is not used here")
                }
            } as SSLSession

        override fun getDelegatedTask(): Runnable? = null

        override fun closeInbound() = Unit

        override fun isInboundDone(): Boolean = false

        override fun closeOutbound() = Unit

        override fun isOutboundDone(): Boolean = false

        override fun getSupportedCipherSuites(): Array<String> = emptyArray()

        override fun getEnabledCipherSuites(): Array<String> = emptyArray()

        override fun setEnabledCipherSuites(suites: Array<out String>) = Unit

        override fun getSupportedProtocols(): Array<String> = emptyArray()

        override fun getEnabledProtocols(): Array<String> = emptyArray()

        override fun setEnabledProtocols(protocols: Array<out String>) = Unit

        override fun beginHandshake() = Unit

        override fun getHandshakeStatus(): SSLEngineResult.HandshakeStatus = SSLEngineResult.HandshakeStatus.NEED_UNWRAP

        override fun setUseClientMode(mode: Boolean) = Unit

        override fun getUseClientMode(): Boolean = true

        override fun setNeedClientAuth(need: Boolean) = Unit

        override fun getNeedClientAuth(): Boolean = false

        override fun setWantClientAuth(want: Boolean) = Unit

        override fun getWantClientAuth(): Boolean = false

        override fun setEnableSessionCreation(flag: Boolean) = Unit

        override fun getEnableSessionCreation(): Boolean = false
    }
}
