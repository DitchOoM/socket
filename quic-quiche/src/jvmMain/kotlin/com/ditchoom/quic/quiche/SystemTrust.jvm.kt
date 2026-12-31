@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.use
import com.ditchoom.quic.NoTrustAnchorsException
import com.ditchoom.quic.quiche.core.edge.addressOf
import com.ditchoom.quic.quiche.core.edge.nullTerminated
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** The JVM's default roots, which BoringSSL checks the chain against in the handshake. */
internal actual val systemTrust: SystemTrust =
    SystemTrust.Roots { api, config, factory ->
        // A store none of whose certificates BoringSSL takes has no root for it.
        if (loadPems(api, config, loadPlatformDefaultCaCertificatesPem(), factory) != 0) throw NoTrustAnchorsException(defaultStores())
    }

/** Files are how quiche takes the system's roots, so [pems] go through a temporary one; quiche's return code. */
private fun loadPems(
    api: QuicheApi,
    config: QuicheConfig,
    pems: List<String>,
    factory: BufferFactory,
): Int {
    val bundle = File.createTempFile("ditchoom-quic-ca", ".pem")
    return try {
        bundle.writeText(pems.joinToString("\n"))
        nullTerminated(bundle.absolutePath, factory).use {
            api.configLoadVerifyLocationsFromFile(config, addressOf(it))
        }
    } finally {
        // The JVM keeps every path registered with deleteOnExit until it exits, even one already deleted.
        val _ = runCatching { if (!bundle.delete()) bundle.deleteOnExit() }
    }
}

/**
 * The JVM's default CA trust anchors as PEM blocks: a [TrustManagerFactory] with a null key store yields the JDK's `cacerts`
 * (or what `javax.net.ssl.trustStore` names). They are all a client trusts: a quiche config starts with none. A store that
 * cannot be read or holds nothing raises [NoTrustAnchorsException].
 */
private fun loadPlatformDefaultCaCertificatesPem(): List<String> {
    val roots =
        try {
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(null as KeyStore?)
            factory.trustManagers.filterIsInstance<X509TrustManager>().flatMap { it.acceptedIssuers.asList() }
        } catch (e: IOException) {
            throw noRoots(e)
        } catch (e: GeneralSecurityException) {
            throw noRoots(e)
        }
    if (roots.isEmpty()) throw NoTrustAnchorsException(defaultStores())
    return roots.distinct().map { encodeCertificateToPem(it) }
}

private fun noRoots(why: Exception): NoTrustAnchorsException = NoTrustAnchorsException(defaultStores()).apply { initCause(why) }

/** Where JSSE looks for the default trust store: what the property names, or `jssecacerts` without it, then `cacerts`. */
private fun defaultStores(): List<String> {
    val (own, common) = listOf("jssecacerts", "cacerts").map { File(System.getProperty("java.home"), "lib/security/$it").path }
    return listOf(System.getProperty("javax.net.ssl.trustStore") ?: own, common)
}

/**
 * PEM-encode a single X.509 certificate (`-----BEGIN CERTIFICATE-----` … base64 DER … `-----END…`).
 *
 * The DER `ByteArray` here is the certificate's own encoding crossing the `java.security` ↔ Base64
 * boundary, not a hot-path buffer — it never touches socket I/O.
 */
private fun encodeCertificateToPem(cert: java.security.cert.X509Certificate): String {
    @Suppress("NoByteArrayInProd") // java.security.cert API surface: getEncoded() returns DER bytes
    val der = cert.encoded
    val base64 =
        java.util.Base64
            .getMimeEncoder(64, byteArrayOf('\n'.code.toByte()))
            .encodeToString(der)
    return "-----BEGIN CERTIFICATE-----\n$base64\n-----END CERTIFICATE-----"
}
