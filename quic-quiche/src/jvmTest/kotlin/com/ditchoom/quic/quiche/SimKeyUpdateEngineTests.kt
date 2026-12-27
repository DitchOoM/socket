package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.sim.QuicheSimLibrary
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testshared.pathOf
import com.ditchoom.testsuite.quic.QuicLargePayloadTestSuite
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib

/**
 * The large-payload transfers of [QuicLargePayloadTestSuite] on the engine's own client and server over loopback UDP, with
 * the AEAD confidentiality limit at 400 packets (RFC 9001 section 6.6). A megabyte is some 900 packets one way, so a
 * connection that never updated its keys would be closed with AEAD_LIMIT_REACHED at the 400th: the transfer passing is the
 * proof that each side started updates (every 200 packets) and read the other's, under real pacing, loss recovery and
 * reordering of the drivers. Runs in `jvmSimTest`: the limit is the simulation library's.
 */
class SimKeyUpdateEngineTests : QuicLargePayloadTestSuite() {
    private fun certPath(name: String): String {
        val url =
            this::class.java.classLoader.getResource("certs/$name")
                ?: error("Test cert not found: certs/$name")
        return java.io.File(url.toURI()).absolutePath
    }

    override fun testTlsConfig() = QuicTlsConfig.of(pemIdentity(pathOf(certPath("cert.crt")), pathOf(certPath("cert.key"))))

    override suspend fun wrapTestBody(block: suspend () -> Unit) =
        skipOnMissingNativeLib(SimKeyUpdateEngineTests::class) {
            loadQuicheApi()
            val hooks = QuicheSimLibrary.keyUpdateHooks()
            hooks.setAeadLimits(confidentiality = 400, integrity = 1L shl 52)
            try {
                block()
            } finally {
                hooks.clearAeadLimits()
            }
        }
}
