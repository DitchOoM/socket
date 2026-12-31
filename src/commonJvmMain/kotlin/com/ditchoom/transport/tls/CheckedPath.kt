package com.ditchoom.transport.tls

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportFailure
import java.security.MessageDigest
import java.security.cert.CertPathBuilder
import java.security.cert.CertStore
import java.security.cert.CertificateException
import java.security.cert.CollectionCertStoreParameters
import java.security.cert.PKIXBuilderParameters
import java.security.cert.PKIXCertPathBuilderResult
import java.security.cert.TrustAnchor
import java.security.cert.X509CertSelector
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager

/**
 * The path by which [manager] trusts [chain], what a server sent, which it accepted before: from the server's own certificate to the root. What
 * the server sent beside that path is not on it. Blocks.
 *
 * @throws java.security.GeneralSecurityException when there is none.
 */
@InternalSocketApi
expect fun checkedPath(
    manager: X509TrustManager,
    chain: Array<X509Certificate>,
    keyExchange: String,
    serverName: String,
): List<X509Certificate>

/**
 * A path from the first of [chain] to a root of [manager] by the JDK's own validation (RFC 5280: signatures, dates, constraints), with the rest
 * of [chain] to pick from.
 */
internal fun builtPath(
    manager: X509TrustManager,
    chain: Array<X509Certificate>,
): List<X509Certificate> {
    val own = chain.first()
    val roots = manager.acceptedIssuers
    // A certificate that is itself a root is trusted as it is; there is nothing above it to look for.
    if (own in roots) return listOf(own)
    val parameters = PKIXBuilderParameters(roots.mapTo(HashSet()) { TrustAnchor(it, null) }, X509CertSelector().apply { certificate = own })
    parameters.isRevocationEnabled = false // the manager had its say on that
    parameters.maxPathLength = chain.size
    parameters.addCertStore(CertStore.getInstance("Collection", CollectionCertStoreParameters(chain.toList())))
    val built = CertPathBuilder.getInstance("PKIX").build(parameters) as PKIXCertPathBuilderResult
    return built.certPath.certificates.map { it as X509Certificate } + built.trustAnchor.trustedCert
}

/** The pin of this certificate's key. */
@InternalSocketApi
fun X509Certificate.keyPin(): KeyPin = KeyPin.ofDigest(sha256(publicKey.encoded))

/** The DER of this certificate, read-only. */
internal fun X509Certificate.der(): ReadBuffer = BufferFactory.managed().wrap(encoded)

@Suppress("NoByteArrayInProd") // java.security hands out and digests a byte[]
internal fun sha256(bytes: ByteArray): ReadBuffer = BufferFactory.managed().wrap(MessageDigest.getInstance("SHA-256").digest(bytes))

/** A check of ours refused the server for [failure]: a trust manager can only throw, so the reason travels in what it throws. */
@InternalSocketApi
class RefusedByCheck(
    val failure: TransportFailure.Tls,
) : CertificateException(failure.description)
