@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testshared.pathOf
import com.ditchoom.testsuite.quic.QuicServerLifecycleTestSuite
import platform.posix.F_OK
import platform.posix.access

/**
 * Kotlin/Native (linuxX64 + linuxArm64) server-lifecycle test — the K/N member of the shared
 * [QuicServerLifecycleTestSuite]. Closes the gap where the suite's black-box invariants
 * (clean close within 2s, no deadlock while connections block, prompt repeated bind/close cycles,
 * streams flow completes on close) ran only on JVM + Apple, never on native Linux. Provides linux
 * cert resolution; native compiles quiche via cinterop, so there is no `UnsatisfiedLinkError` skip
 * path (the default pass-through [wrapTestBody] is correct).
 */
class LinuxQuicServerLifecycleTests : QuicServerLifecycleTestSuite() {
    private fun certPath(name: String): String {
        val candidates = listOf("testcerts/$name", "quic-quiche/testcerts/$name")
        return candidates.firstOrNull { access(it, F_OK) == 0 }
            ?: error("Test cert not found: $name (tried $candidates)")
    }

    override fun testTlsConfig() = QuicTlsConfig.of(pemIdentity(pathOf(certPath("cert.crt")), pathOf(certPath("cert.key"))))
}
