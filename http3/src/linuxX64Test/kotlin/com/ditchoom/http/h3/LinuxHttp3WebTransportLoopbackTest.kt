@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.http.h3

import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testshared.pathOf
import platform.posix.F_OK
import platform.posix.access

/** linuxX64 subclass of [Http3WebTransportLoopbackTestSuite]; it finds its certificates as [LinuxHttp3LoopbackTest] does. */
class LinuxHttp3WebTransportLoopbackTest : Http3WebTransportLoopbackTestSuite() {
    private fun certPath(name: String): String {
        val candidates =
            listOf(
                "testcerts/$name",
                "http3/testcerts/$name",
            )
        return candidates.firstOrNull { access(it, F_OK) == 0 }
            ?: error("Test cert not found: $name (tried $candidates)")
    }

    override fun testTlsConfig() = QuicTlsConfig.of(pemIdentity(pathOf(certPath("cert.crt")), pathOf(certPath("cert.key"))))
}
