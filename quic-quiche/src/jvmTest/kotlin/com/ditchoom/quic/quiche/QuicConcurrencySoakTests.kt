package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testshared.pathOf
import com.ditchoom.testsuite.quic.QuicConcurrencySoakTestSuite
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib

/**
 * JVM concurrency + soak test — the JVM member of the shared [QuicConcurrencySoakTestSuite]. Provides
 * JVM cert resolution (classpath `certs/`) and the shared `skipOnMissingNativeLib` hook. The test
 * bodies live in the common suite, guaranteeing parity with the Linux K/N port.
 */
class QuicConcurrencySoakTests : QuicConcurrencySoakTestSuite() {
    private fun certPath(name: String): String {
        val url =
            this::class.java.classLoader.getResource("certs/$name")
                ?: error("Test cert not found: certs/$name")
        return java.io.File(url.toURI()).absolutePath
    }

    override fun testTlsConfig() = QuicTlsConfig.of(pemIdentity(pathOf(certPath("cert.crt")), pathOf(certPath("cert.key"))))

    override suspend fun wrapTestBody(block: suspend () -> Unit) = skipOnMissingNativeLib(QuicConcurrencySoakTests::class, block)
}
