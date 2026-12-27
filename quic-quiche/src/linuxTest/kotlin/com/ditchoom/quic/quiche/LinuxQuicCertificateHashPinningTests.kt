@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.fromHexString
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testshared.pathOf
import com.ditchoom.testsuite.quic.QuicCertificateHashPinningTestSuite
import com.ditchoom.transport.tls.CertificateHash
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import platform.posix.F_OK
import platform.posix.access
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread

/**
 * Kotlin/Native (linuxX64) member of the shared [QuicCertificateHashPinningTestSuite] — validates the
 * cinterop [CinteropQuicheApi.connPeerCert] verifier at runtime. Native compiles quiche via cinterop, so
 * there is no `UnsatisfiedLinkError` skip path.
 */
class LinuxQuicCertificateHashPinningTests : QuicCertificateHashPinningTestSuite() {
    private fun certPath(name: String): String {
        val candidates = listOf("testcerts/$name", "quic-quiche/testcerts/$name")
        return candidates.firstOrNull { access(it, F_OK) == 0 }
            ?: error("Test cert not found: $name (tried $candidates)")
    }

    /** Read a (text) fixture file via posix — test-only, no buffer-lib dependency needed. */
    private fun readFileText(path: String): String =
        memScoped {
            val fp = fopen(path, "r") ?: error("Cannot open $path")
            try {
                val sb = StringBuilder()
                val bufSize = 4096
                val buf = allocArray<ByteVar>(bufSize)
                while (true) {
                    val n = fread(buf, 1.convert(), (bufSize - 1).convert(), fp).toInt()
                    if (n <= 0) break
                    buf[n] = 0
                    sb.append(buf.toKString())
                }
                sb.toString()
            } finally {
                fclose(fp)
            }
        }

    override fun fixtureTlsConfig(name: String) =
        QuicTlsConfig.of(pemIdentity(pathOf(certPath("$name.crt")), pathOf(certPath("$name.key"))))

    override fun fixtureLeafHash(name: String): CertificateHash {
        // The build writes `<name>.sha256` (lowercase hex of the leaf DER, computed by java.security —
        // an impl independent of the verifier under test) alongside the cert, so the K/N test reads the
        // expected pin from disk rather than hard-coding a hash that drifts every regeneration.
        return CertificateHash.sha256(BufferFactory.deterministic().fromHexString(readFileText(certPath("$name.sha256")).trim())).fold({
            it
        }, { error("$it") })
    }

    // Linux enforces the W3C constraints via its BoringSSL-cinterop parser ([parsePinnedLeafFieldsLinux]),
    // so the constraint-reject tests run (inherits enforcesW3cConstraints() = true).
}
