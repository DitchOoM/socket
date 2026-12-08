package com.ditchoom.socket.quic

import com.ditchoom.socket.testsuite.quic.QuicPassiveMigrationTestSuite
import com.ditchoom.socket.testsuite.quic.RebindingProxy
import com.ditchoom.socket.testsuite.quic.skipOnMissingNativeLib

/**
 * JVM passive NAT-rebind migration test — the JVM member of the shared [QuicPassiveMigrationTestSuite].
 *
 * Provides the JVM cert resolution (classpath `certs/`), the shared `skipOnMissingNativeLib` hook
 * (so a missing JNI/FFM quiche native skips cleanly), and a [RebindingProxy] backed by a shared
 * non-blocking [SelectorDatagramRelay]. The test body itself lives in the common suite, guaranteeing
 * parity with the Linux K/N port.
 */
class QuicPassiveMigrationTests : QuicPassiveMigrationTestSuite() {
    private fun certPath(name: String): String {
        val url =
            this::class.java.classLoader.getResource("certs/$name")
                ?: error("Test cert not found: certs/$name")
        return java.io.File(url.toURI()).absolutePath
    }

    override fun testTlsConfig() = QuicTlsConfig(certChainPath = certPath("cert.crt"), privKeyPath = certPath("cert.key"))

    override suspend fun wrapTestBody(block: suspend () -> Unit) = skipOnMissingNativeLib(QuicPassiveMigrationTests::class, block)

    override fun createRebindingProxy(serverPort: Int): RebindingProxy = DatagramChannelRebindingProxy(serverPort)
}
