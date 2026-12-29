@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.tls.TlsVersion
import platform.Foundation.NSData
import platform.Foundation.create

/**
 * Security.framework refuses [AlpnTestCertificate] under every TLS server policy ("not standards compliant": a 100-year
 * validity and no serverAuth extended key usage), whatever the anchors; the server here presents [CompliantTestCertificate].
 */
internal actual suspend fun startTrustedNameServer(version: TlsVersion): SessionTlsServer =
    startSessionTlsServer(version, emptyList(), SessionsHeld.InTickets, CompliantTestCertificate.made)

internal actual suspend fun trustingTheTestCertificate(block: suspend (TestClients) -> Unit) {
    val anchors = TrustAnchors.Only(listOf(derOf(CompliantTestCertificate.made.certPem)))
    block(TestClients { NWTcpConnection(it, NetworkBinding.DefaultRoute, anchors) })
}

/** A certificate and its key, as PEM. */
internal class TestCertificate(
    val certPem: String,
    val keyPem: String,
)

/**
 * A self-signed P-256 certificate for `localhost` / `127.0.0.1` / `::1` that Apple's TLS server requirements accept: 30 days,
 * serverAuth only, made each week by the build ([CompliantTestCertificatePem]).
 */
internal object CompliantTestCertificate {
    val made: TestCertificate = TestCertificate(CompliantTestCertificatePem.CERT, CompliantTestCertificatePem.KEY)
}

/** The DER bytes of a one-certificate [pem]. */
internal fun derOf(pem: String): NSData {
    val base64 = pem.lines().filterNot { it.startsWith("-----") }.joinToString("")
    return NSData.create(base64EncodedString = base64, options = 0u) ?: error("not base64: $pem")
}
