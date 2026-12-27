package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testshared.pathOf
import com.ditchoom.testsuite.quic.ImpairingProxy
import com.ditchoom.testsuite.quic.ImpairmentPolicy
import com.ditchoom.testsuite.quic.QuicImpairmentTestSuite
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib

/**
 * JVM network-impairment test — the JVM member of the shared [QuicImpairmentTestSuite].
 *
 * Provides JVM cert resolution (classpath `certs/`), the shared `skipOnMissingNativeLib` hook (so a
 * missing JNI/FFM quiche native skips cleanly), and the shared [DatagramChannelImpairingProxy] (in
 * `sharedJvmTestProtocol`, also used by the Android member). The test bodies live in the common suite,
 * guaranteeing parity with the Linux K/N port.
 */
class QuicImpairmentTests : QuicImpairmentTestSuite() {
    private fun certPath(name: String): String {
        val url =
            this::class.java.classLoader.getResource("certs/$name")
                ?: error("Test cert not found: certs/$name")
        return java.io.File(url.toURI()).absolutePath
    }

    override fun testTlsConfig() = QuicTlsConfig.of(pemIdentity(pathOf(certPath("cert.crt")), pathOf(certPath("cert.key"))))

    override suspend fun wrapTestBody(block: suspend () -> Unit) = skipOnMissingNativeLib(QuicImpairmentTests::class, block)

    override fun createImpairingProxy(
        serverPort: Int,
        policy: ImpairmentPolicy,
    ): ImpairingProxy = DatagramChannelImpairingProxy(serverPort, policy)
}
