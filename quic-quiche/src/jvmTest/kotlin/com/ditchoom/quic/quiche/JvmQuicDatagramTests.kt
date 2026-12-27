package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testshared.pathOf
import com.ditchoom.testsuite.quic.QuicDatagramTestSuite
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib

/** JVM member of [QuicDatagramTestSuite] — classpath cert resolution + UnsatisfiedLinkError skip. */
class JvmQuicDatagramTests : QuicDatagramTestSuite() {
    private fun certPath(name: String): String {
        val url =
            this::class.java.classLoader.getResource("certs/$name")
                ?: error("Test cert not found: certs/$name")
        return java.io.File(url.toURI()).absolutePath
    }

    override fun testTlsConfig() = QuicTlsConfig.of(pemIdentity(pathOf(certPath("cert.crt")), pathOf(certPath("cert.key"))))

    override suspend fun wrapTestBody(block: suspend () -> Unit) = skipOnMissingNativeLib(JvmQuicDatagramTests::class, block)
}
