@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.testsuite.quic.QuicIdleTimeoutTestSuite
import platform.posix.F_OK
import platform.posix.access

/**
 * Kotlin/Native (linuxX64) idle-timeout / keepalive test — the K/N member of the shared
 * [QuicIdleTimeoutTestSuite]. Provides linuxX64 cert resolution; native compiles quiche via cinterop,
 * so there is no `UnsatisfiedLinkError` skip path.
 */
class LinuxQuicIdleTimeoutTests : QuicIdleTimeoutTestSuite() {
    private fun certPath(name: String): String {
        val candidates = listOf("testcerts/$name", "quic-quiche/testcerts/$name")
        return candidates.firstOrNull { access(it, F_OK) == 0 }
            ?: error("Test cert not found: $name (tried $candidates)")
    }

    override fun testTlsConfig() = QuicTlsConfig(certChainPath = certPath("cert.crt"), privKeyPath = certPath("cert.key"))
}
