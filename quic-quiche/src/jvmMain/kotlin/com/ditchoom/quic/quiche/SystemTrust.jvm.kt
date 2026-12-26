package com.ditchoom.quic.quiche

/** The JVM's default roots, which BoringSSL checks the chain against in the handshake. */
internal actual val systemTrust: SystemTrust = SystemTrust.Roots(::loadPlatformDefaultCaCertificatesPem)

/**
 * Load the JVM's default CA trust anchors as PEM blocks.
 *
 * quiche's bundled BoringSSL has no default verify paths, so a `verify_peer = true` handshake with no
 * caller-pinned anchors would have an empty trust store and reject every real server. We materialise
 * the platform default store ourselves: [TrustManagerFactory] with a null key store yields the JDK
 * `cacerts` (or `javax.net.ssl.trustStore`), and we PEM-encode each trusted root for [writeCaBundleToTempFile] → `load_verify_locations`.
 *
 * Returns an empty list if no default trust manager / no anchors are available, in which case the
 * caller loads nothing and the handshake behaves as before (BoringSSL default paths, if any).
 */
private fun loadPlatformDefaultCaCertificatesPem(): List<String> =
    runCatching {
        val tmf =
            javax.net.ssl.TrustManagerFactory
                .getInstance(
                    javax.net.ssl.TrustManagerFactory
                        .getDefaultAlgorithm(),
                )
        tmf.init(null as java.security.KeyStore?)
        tmf.trustManagers
            .filterIsInstance<javax.net.ssl.X509TrustManager>()
            .flatMap { it.acceptedIssuers.asList() }
            .distinct()
            .map { encodeCertificateToPem(it) }
    }.getOrDefault(emptyList())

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
