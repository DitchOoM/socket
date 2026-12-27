package com.ditchoom.tcp

import com.ditchoom.transport.ChainFault
import com.ditchoom.transport.PresentedChain
import com.ditchoom.transport.tls.HostnameCheck
import java.net.Socket
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedTrustManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/**
 * The name is checked inside the handshake, where the trust manager is asked, whatever that manager itself makes of the name: the server gets
 * an alert, and the client's own certificate is not shown to a server of another name.
 */
class ServerNameInTheHandshakeTests {
    private val chain =
        arrayOf(
            CertificateFactory
                .getInstance("X.509")
                .generateCertificate(TlsNamesFixtures.NAMES.certificate.byteInputStream()) as X509Certificate,
        )

    @Test
    fun aManagerThatChecksNoNameDoesNotSwitchTheCheckOff() {
        val refused = assertFailsWith<CertificateException> { asked(HostnameCheck.Required, "other.test") }
        val told = assertNotNull(JvmChainRejection.of(refused, "other.test"))
        assertEquals(ChainFault.NameMismatch, told.verdict.fault)
        assertIs<PresentedChain.Certificates>(told.chain)
        asked(HostnameCheck.Required, "names.test")
    }

    @Test
    fun aConnectionThatAsksForNoNameIsAskedForNone() = asked(HostnameCheck.Skipped, "other.test")

    private fun asked(
        hostname: HostnameCheck,
        host: String,
    ) = ChainReportingTrustManager(AnyChain, hostname)
        .checkServerTrusted(chain, "ECDHE_ECDSA", SSLContext.getDefault().createSSLEngine(host, 443))

    private object AnyChain : X509ExtendedTrustManager() {
        override fun checkClientTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
        ) = Unit

        override fun checkClientTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
            socket: Socket?,
        ) = Unit

        override fun checkClientTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
            engine: SSLEngine?,
        ) = Unit

        override fun checkServerTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
        ) = Unit

        override fun checkServerTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
            socket: Socket?,
        ) = Unit

        override fun checkServerTrusted(
            chain: Array<out X509Certificate>?,
            authType: String?,
            engine: SSLEngine?,
        ) = Unit

        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }
}
