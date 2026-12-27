package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testshared.pathOf
import com.ditchoom.testsuite.quic.QuicCertificateHashPinningTestSuite
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.transport.tls.CertificateHash
import java.io.File
import java.security.MessageDigest
import java.security.cert.CertificateFactory

/**
 * JVM member of the shared [QuicCertificateHashPinningTestSuite]. Provides JVM cert resolution, computes
 * the expected leaf-cert SHA-256 via `java.security` (independent of the impl under test), and maps
 * `UnsatisfiedLinkError` to a skip. Runs against the JNI backend in the Gradle test classpath.
 */
class JvmQuicCertificateHashPinningTests : QuicCertificateHashPinningTestSuite() {
    private fun certPath(name: String): String {
        val url =
            this::class.java.classLoader.getResource("certs/$name")
                ?: error("Test cert not found: certs/$name")
        return File(url.toURI()).absolutePath
    }

    override fun fixtureTlsConfig(name: String) =
        QuicTlsConfig.of(pemIdentity(pathOf(certPath("$name.crt")), pathOf(certPath("$name.key"))))

    override fun fixtureLeafHash(name: String): CertificateHash {
        val cf = CertificateFactory.getInstance("X.509")
        val cert = File(certPath("$name.crt")).inputStream().use { cf.generateCertificate(it) }
        val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded) // ByteArray — test code
        val buf = BufferFactory.Default.allocate(digest.size.bytes)
        digest.forEach { buf.writeByte(it) }
        buf.resetForRead()
        return CertificateHash.sha256(buf).fold({ it }, { error("$it") })
    }

    override suspend fun wrapTestBody(block: suspend () -> Unit) = skipOnMissingNativeLib(JvmQuicCertificateHashPinningTests::class, block)
}
