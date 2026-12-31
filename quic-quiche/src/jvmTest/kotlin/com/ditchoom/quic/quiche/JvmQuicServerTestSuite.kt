package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testshared.pathOf
import com.ditchoom.testsuite.quic.QuicServerTestSuite
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib

/**
 * JVM subclass of [QuicServerTestSuite].
 *
 * The base suite calls the top-level `serveQuic` / `connectQuic` entry points directly.
 * Native-lib absence (`UnsatisfiedLinkError` from the lazy `loadQuicheApi()` inside them) is converted to a JUnit
 * assumption by [wrapTestBody] so the test is skipped instead of failing
 * on machines where the quiche JNI hasn't been built (typically non-Linux
 * / non-macOS hosts).
 */
class JvmQuicServerTestSuite : QuicServerTestSuite() {
    private fun certPath(name: String): String {
        val url =
            this::class.java.classLoader.getResource("certs/$name")
                ?: error("Test cert not found: certs/$name")
        return java.io.File(url.toURI()).absolutePath
    }

    override fun testTlsConfig() = QuicTlsConfig.of(pemIdentity(pathOf(certPath("cert.crt")), pathOf(certPath("cert.key"))))

    override fun localhostTlsConfig() = QuicTlsConfig.of(pemIdentity(pathOf(certPath("localhost.crt")), pathOf(certPath("localhost.key"))))

    override fun localhostCertPem() = java.io.File(certPath("localhost.crt")).readText()

    override fun unrelatedCaPem() = java.io.File(certPath("client-a.crt")).readText()

    /** The source the kernel picks for a documentation-prefix destination, per family; `connect` sends nothing. */
    override fun hostInterfaceAddresses(): List<String> =
        listOf("192.0.2.1", "2001:db8::1").mapNotNull { target ->
            runCatching {
                java.net.DatagramSocket().use { socket ->
                    socket.connect(java.net.InetSocketAddress(java.net.InetAddress.getByName(target), 9))
                    socket.localAddress
                        .takeUnless { it.isAnyLocalAddress }
                        ?.hostAddress
                        ?.substringBefore('%')
                }
            }.getOrNull()
        }

    override suspend fun wrapTestBody(block: suspend () -> Unit) = skipOnMissingNativeLib(JvmQuicServerTestSuite::class, block)
}
