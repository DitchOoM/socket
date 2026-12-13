@file:OptIn(kotlin.experimental.ExperimentalNativeApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.trust.AppleTrustSource
import com.ditchoom.testsuite.quic.ServerCertVerifierTestSuite

/**
 * Apple member of [ServerCertVerifierTestSuite]. On iOS its third test also exercises the SecTrust path:
 * with verifyPeer on and the default [AppleTrustSource.SystemTrustStore], the device trust store refuses
 * the self-signed chain before the verifier is asked.
 */
class AppleServerCertVerifierTests : ServerCertVerifierTestSuite() {
    override fun twoCertificateChainTlsConfig() =
        QuicTlsConfig(
            certChainPath = AppleTestCerts.requireGenerated("two-cert-chain.crt"),
            privKeyPath = AppleTestCerts.requireGenerated("cert.key"),
        )

    override fun twoCertificateChainPem(): String = AppleTestCerts.readText(AppleTestCerts.requireGenerated("two-cert-chain.crt"))

    override suspend fun wrapTestBody(block: suspend () -> Unit) =
        AppleTestCerts.skippingWhenSimulatorLacksFixtures(AppleServerCertVerifierTests::class) {
            // The iOS family checks the server with SecTrust after the handshake; macOS leaves the check to BoringSSL.
            if (kotlin.native.Platform.osFamily == kotlin.native.OsFamily.MACOSX) {
                block()
            } else {
                AppleSecTrustProbe.runningOnlyWhenSecTrustWorks(AppleServerCertVerifierTests::class, block)
            }
        }
}
