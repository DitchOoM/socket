@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import platform.Foundation.NSData
import platform.Foundation.NSString
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.stringWithContentsOfFile
import platform.posix.remove
import platform.posix.rmdir
import platform.posix.system
import kotlin.random.Random

/**
 * Security.framework refuses [AlpnTestCertificate] under every TLS server policy ("not standards compliant": a 100-year
 * validity and no serverAuth extended key usage), whatever the anchors; the server here presents [CompliantTestCertificate].
 */
internal actual suspend fun startTrustedNameServer(version: TlsVersion): SessionTlsServer =
    startSessionTlsServer(version, emptyList(), SessionsHeld.InTickets, CompliantTestCertificate.made)

internal actual suspend fun trustingTheTestCertificate(block: suspend (TestClients) -> Unit) {
    val anchors = TrustAnchors.Only(listOf(derOf(CompliantTestCertificate.made.certPem)))
    block(TestClients { NWClientSocketWrapper(it, anchors) })
}

/** A certificate and its key, as PEM. */
internal class TestCertificate(
    val certPem: String,
    val keyPem: String,
)

/**
 * A self-signed P-256 certificate for `localhost` / `127.0.0.1` / `::1` that Apple's TLS server requirements accept: valid
 * for 30 days from when the test run made it (with the system's LibreSSL), serverAuth only.
 */
internal object CompliantTestCertificate {
    val made: TestCertificate by lazy { make() }

    private fun make(): TestCertificate {
        val directory = "${NSTemporaryDirectory()}compliant-cert-${Random.nextLong().toULong()}"
        val config = "$directory/req.cnf"
        val key = "$directory/key.pem"
        val cert = "$directory/cert.pem"
        val script =
            """
            set -e
            mkdir -p '$directory'
            printf '%s\n' '[req]' 'distinguished_name = dn' 'x509_extensions = ext' 'prompt = no' '[dn]' 'CN = localhost' \
              '[ext]' 'subjectAltName = DNS:localhost,IP:127.0.0.1,IP:::1' 'extendedKeyUsage = serverAuth' \
              'basicConstraints = critical,CA:FALSE' 'keyUsage = critical,digitalSignature' > '$config'
            /usr/bin/openssl ecparam -name prime256v1 -genkey -noout -out '$key'
            /usr/bin/openssl req -x509 -new -key '$key' -days 30 -sha256 -config '$config' -out '$cert' 2>/dev/null
            """.trimIndent()
        check(system(script) == 0) { "openssl could not make a certificate in $directory" }
        try {
            return TestCertificate(read(cert), read(key))
        } finally {
            listOf(config, key, cert).forEach { remove(it) }
            rmdir(directory)
        }
    }

    private fun read(path: String): String =
        NSString.stringWithContentsOfFile(path, NSUTF8StringEncoding, null) ?: error("cannot read $path")
}

/** The DER bytes of a one-certificate [pem]. */
private fun derOf(pem: String): NSData {
    val base64 = pem.lines().filterNot { it.startsWith("-----") }.joinToString("")
    return NSData.create(base64EncodedString = base64, options = 0u) ?: error("not base64: $pem")
}
