package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.trust.AppleTrustSource
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testshared.pathOf
import com.ditchoom.testsuite.quic.ServerCertVerifierTestSuite

/**
 * Apple member of [ServerCertVerifierTestSuite]. Its third test also exercises the SecTrust path:
 * with verifyPeer on and the default [AppleTrustSource.SystemTrustStore], the system's trust store refuses
 * the self-signed chain before the verifier is asked.
 */
class AppleServerCertVerifierTests : ServerCertVerifierTestSuite() {
    override fun twoCertificateChainTlsConfig() =
        QuicTlsConfig.of(
            pemIdentity(pathOf(AppleTestCerts.requireGenerated("two-cert-chain.crt")), pathOf(AppleTestCerts.requireGenerated("cert.key"))),
        )

    override fun twoCertificateChainPem(): String = AppleTestCerts.readText(AppleTestCerts.requireGenerated("two-cert-chain.crt"))

    override suspend fun wrapTestBody(block: suspend () -> Unit) =
        AppleTestCerts.skippingWhenSimulatorLacksFixtures(AppleServerCertVerifierTests::class) {
            AppleSecTrustProbe.runningOnlyWhenSecTrustWorks(AppleServerCertVerifierTests::class, block)
        }
}
