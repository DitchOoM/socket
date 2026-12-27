package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testshared.pathOf
import com.ditchoom.testsuite.quic.QuicConnectCancelTestSuite
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib

/** JVM run of the shared [QuicConnectCancelTestSuite]. */
class JvmQuicConnectCancelTestSuite : QuicConnectCancelTestSuite() {
    private fun certPath(name: String): String {
        val url =
            this::class.java.classLoader.getResource("certs/$name")
                ?: error("Test cert not found: certs/$name")
        return java.io.File(url.toURI()).absolutePath
    }

    override fun testTlsConfig() = QuicTlsConfig.of(pemIdentity(pathOf(certPath("cert.crt")), pathOf(certPath("cert.key"))))

    override suspend fun wrapTestBody(block: suspend () -> Unit) = skipOnMissingNativeLib(JvmQuicConnectCancelTestSuite::class, block)

    // Where the process's descriptors are a directory (Linux, macOS), the sweep checks that none is left.
    private val fdDirectory = java.io.File("/dev/fd")

    override fun listsDescriptors() = fdDirectory.list() != null

    override fun openDescriptors(): Set<Int> = fdDirectory.list().orEmpty().mapNotNullTo(HashSet()) { it.toIntOrNull() }
}
