@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testshared.pathOf
import com.ditchoom.testsuite.quic.QuicDatagramTestSuite
import platform.posix.F_OK
import platform.posix.access

/** Linux K/Native member of [QuicDatagramTestSuite]. cinterop is fixed at compile time — no skip needed. */
class LinuxQuicDatagramTests : QuicDatagramTestSuite() {
    private fun certPath(name: String): String {
        val candidates =
            listOf(
                "testcerts/$name",
                "quic-quiche/testcerts/$name",
            )
        return candidates.firstOrNull { access(it, F_OK) == 0 }
            ?: error("Test cert not found: $name (tried $candidates)")
    }

    override fun testTlsConfig() = QuicTlsConfig.of(pemIdentity(pathOf(certPath("cert.crt")), pathOf(certPath("cert.key"))))
}
