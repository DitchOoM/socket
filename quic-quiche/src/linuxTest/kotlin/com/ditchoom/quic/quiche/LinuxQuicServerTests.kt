@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testshared.pathOf
import com.ditchoom.testsuite.quic.QuicServerTestSuite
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

class LinuxQuicServerTests : QuicServerTestSuite() {
    private fun certPath(name: String): String {
        val candidates =
            listOf(
                "testcerts/$name",
                "quic-quiche/testcerts/$name",
            )
        return candidates.firstOrNull { access(it, F_OK) == 0 }
            ?: error("Test cert not found: $name (tried $candidates)")
    }

    /** Read a (text) cert file into a String via posix — test-only, no buffer-lib dependency needed. */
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

    override fun testTlsConfig() = QuicTlsConfig.of(pemIdentity(pathOf(certPath("cert.crt")), pathOf(certPath("cert.key"))))

    override fun localhostTlsConfig() = QuicTlsConfig.of(pemIdentity(pathOf(certPath("localhost.crt")), pathOf(certPath("localhost.key"))))

    override fun localhostCertPem() = readFileText(certPath("localhost.crt"))

    override fun unrelatedCaPem() = readFileText(certPath("client-a.crt"))

    // Native targets compile quiche via cinterop — wrapTestBody stays
    // default (pass-through), no UnsatisfiedLinkError skip needed.
}
