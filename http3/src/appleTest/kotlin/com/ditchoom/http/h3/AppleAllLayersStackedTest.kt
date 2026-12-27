// Platform.osFamily, used only to name the platform in the no-engine skip's detail.
@file:OptIn(kotlin.experimental.ExperimentalNativeApi::class)

package com.ditchoom.http.h3

import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.ServerCertificateConstraintSupport
import com.ditchoom.quic.serverCertificateConstraintSupport
import com.ditchoom.testkit.fixtures.TestCerts
import com.ditchoom.testkit.fixtures.locateTestCerts
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.testshared.pathOf

/** Apple subclass of [AllLayersStackedSuite]: it skips as [AppleHttp3WebTransportLoopbackTest] does, and its server identity is PKCS#12. */
class AppleAllLayersStackedTest : AllLayersStackedSuite() {
    private val certs = locateTestCerts(moduleDir = pathOf("http3"))

    override val identityIsPkcs12: Boolean get() = true

    override fun testTlsConfig(): QuicTlsConfig {
        val available =
            certs as? TestCerts.Available
                ?: error("testTlsConfig() reached with no fixtures; wrapTestBody should have skipped first")
        return QuicTlsConfig.of(pemIdentity(available.certChainPath, available.privKeyPath))
    }

    override suspend fun wrapTestBody(block: suspend () -> Unit) {
        if (serverCertificateConstraintSupport is ServerCertificateConstraintSupport.NoQuicEngine) {
            return recordSkip(
                AppleAllLayersStackedTest::class,
                SkipReason.TransportUnavailable("${kotlin.native.Platform.osFamily} has no quiche target, so no connect or serve can run"),
                SkipGate.HostCannotProvideIt(capability = "a QUIC engine"),
            )
        }
        when (certs) {
            is TestCerts.Unavailable -> recordSkip(AppleAllLayersStackedTest::class, certs.asSkipReason())
            is TestCerts.Available -> block()
        }
    }
}
