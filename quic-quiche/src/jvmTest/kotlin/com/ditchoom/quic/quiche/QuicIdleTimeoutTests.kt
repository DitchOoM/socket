package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.testsuite.quic.QuicIdleTimeoutTestSuite
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib

/**
 * JVM idle-timeout / keepalive test — the JVM member of the shared [QuicIdleTimeoutTestSuite]. Provides
 * JVM cert resolution and the shared `skipOnMissingNativeLib` hook.
 */
class QuicIdleTimeoutTests : QuicIdleTimeoutTestSuite() {
    private fun certPath(name: String): String {
        val url =
            this::class.java.classLoader.getResource("certs/$name")
                ?: error("Test cert not found: certs/$name")
        return java.io.File(url.toURI()).absolutePath
    }

    override fun testTlsConfig() = QuicTlsConfig(certChainPath = certPath("cert.crt"), privKeyPath = certPath("cert.key"))

    override suspend fun wrapTestBody(block: suspend () -> Unit) = skipOnMissingNativeLib(QuicIdleTimeoutTests::class, block)
}
