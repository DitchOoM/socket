@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.http.h3

import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testshared.pathOf
import platform.posix.F_OK
import platform.posix.access

/**
 * linuxX64 subclass of [Http3LoopbackTestSuite]. The test binary whole-archives `libquiche.a`
 * (see build.gradle.kts), so the in-process QUIC server links and runs natively. Cert/key paths are
 * probed on the filesystem relative to the test's working directory, mirroring `:quic`'s
 * `LinuxQuicServerTests`. Native targets keep the default pass-through [wrapTestBody] — the cinterop
 * binding is fixed at compile time, so there's no `UnsatisfiedLinkError` to translate.
 */
class LinuxHttp3LoopbackTest : Http3LoopbackTestSuite() {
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
