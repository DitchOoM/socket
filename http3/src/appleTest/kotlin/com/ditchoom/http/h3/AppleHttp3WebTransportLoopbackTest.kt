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

/**
 * Apple subclass of [Http3WebTransportLoopbackTestSuite], on the quiche backend. It skips as [AppleHttp3LoopbackTest]
 * does: a typed skip where the platform has no QUIC engine or the test certificates cannot be found.
 */
class AppleHttp3WebTransportLoopbackTest : Http3WebTransportLoopbackTestSuite() {
    private val certs = locateTestCerts(moduleDir = pathOf("http3"))

    override fun testTlsConfig(): QuicTlsConfig {
        val available =
            certs as? TestCerts.Available
                ?: error("testTlsConfig() reached with no fixtures; wrapTestBody should have skipped first")
        return QuicTlsConfig.of(pemIdentity(available.certChainPath, available.privKeyPath))
    }

    /**
     * Skip only for a cause that is actually present — a **measurement**, not an inference.
     *
     * This used to read `osFamily != MACOSX`, i.e. "a simulator, therefore no fixtures". One
     * predicate was standing in for two unrelated facts, and #359 proved it by fixing only one of
     * them: with the fixtures exported, tvOS and watchOS stopped skipping and immediately failed 31
     * tests each with `UnsupportedOperationException`, because **those platforms have no quiche
     * target at all** (Rust Tier-3 — #376). The old inference had been hiding that behind a reason
     * that named the wrong cause; it could not tell the two apart, so it could not report them.
     *
     * Both causes are now asked about separately, in the order a reader would:
     *
     *  1. **Is there an engine?** [serverCertificateConstraintSupport] is the platform's own sealed
     *     answer, and [ServerCertificateConstraintSupport.NoQuicEngine] is documented to mean
     *     exactly "no QUIC engine on this platform: no connect or serve can run, so no
     *     certificate is ever read". Reused rather than adding a
     *     parallel capability query, so one value decides this and the two cannot disagree.
     *  2. **Are the fixtures there?** Only meaningful once there is an engine to use them.
     *
     * The gates differ, and that is the point. (1) is [SkipGate.HostCannotProvideIt]: no lane
     * setting can put quiche on watchOS, so `SOCKET_REQUIRE_ALL_TESTS` must not turn it red — the
     * skip stays *visible* in the inventory without being *fatal*. (2) keeps the default gate,
     * because a lane that promises a filesystem and then has no cert is a broken lane.
     */
    override suspend fun wrapTestBody(block: suspend () -> Unit) {
        if (serverCertificateConstraintSupport is ServerCertificateConstraintSupport.NoQuicEngine) {
            return recordSkip(
                AppleHttp3WebTransportLoopbackTest::class,
                SkipReason.TransportUnavailable(
                    "${kotlin.native.Platform.osFamily} has no quiche target (Rust Tier-3 — #376), so no " +
                        "connect or serve can run and no certificate is ever read",
                ),
                SkipGate.HostCannotProvideIt(capability = "a QUIC engine"),
            )
        }
        when (certs) {
            is TestCerts.Unavailable -> recordSkip(AppleHttp3WebTransportLoopbackTest::class, certs.asSkipReason())
            is TestCerts.Available -> block()
        }
    }
}
