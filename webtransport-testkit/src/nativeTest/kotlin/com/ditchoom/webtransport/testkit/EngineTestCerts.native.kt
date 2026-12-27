@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.webtransport.testkit

import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testshared.pathOf
import platform.posix.F_OK
import platform.posix.access
import kotlin.test.fail

/**
 * The committed pair, wherever this binary was started: a lane runs the kexe from the repository root (the CI integration lane does,
 * so the module's own directory is a relative path from there), a Gradle test task runs it in the module directory. A pair is taken
 * whole from one directory, never a certificate from one and a key from the other.
 */
internal fun engineTestTlsConfig(): QuicTlsConfig {
    val roots = listOf("testcerts", "webtransport-testkit/testcerts")
    val root =
        roots.firstOrNull { access("$it/cert.crt", F_OK) == 0 && access("$it/cert.key", F_OK) == 0 }
            ?: fail("no cert.crt and cert.key pair in any of $roots, relative to the working directory")
    return QuicTlsConfig.of(pemIdentity(pathOf("$root/cert.crt"), pathOf("$root/cert.key")))
}
