package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testshared.pathOf
import com.ditchoom.testsuite.quic.QuicServerTestSuite

/**
 * Apple K/Native member of [QuicServerTestSuite] — the Apple counterpart of [JvmQuicServerTestSuite],
 * [LinuxQuicServerTests] and `AndroidQuicServerTests` (issue #296). This is the big one: bind/accept,
 * stream echo, bidi + uni streams, stream reset, CA-pinned trust, `closeWithError` round-tripping,
 * port sharing with a UDP mux, and rapid bind/connect/close cycles.
 *
 * Apple is a Cloudflare-quiche backend like every other member, so it overrides none of the suite's
 * `open` assertion hooks: `assertResetObservedByPeer` (a peer reset surfaces as
 * [com.ditchoom.outcome.End.PeerReset]) and `connectionCloseWithErrorIsObservedByPeer` (quiche
 * sends a real CONNECTION_CLOSE and reads the peer's code back through `quiche_conn_peer_error`) hold
 * here exactly as on JVM/Linux.
 *
 * Cert resolution: [testTlsConfig] is the committed identity. The two CA-trust tests additionally need
 * the **build-generated** short-lived `localhost` identity, which cannot be embedded — see
 * [AppleTestCerts.requireGenerated]. Both resolve from the module's `testcerts/`: by cwd on macOS K/N,
 * by the exported absolute path on a simulator, so every test runs on both.
 */
class AppleQuicServerTests : QuicServerTestSuite() {
    override fun testTlsConfig() = AppleTestCerts.tlsConfig

    override fun localhostTlsConfig() =
        QuicTlsConfig.of(
            pemIdentity(pathOf(AppleTestCerts.requireGenerated("localhost.crt")), pathOf(AppleTestCerts.requireGenerated("localhost.key"))),
        )

    override fun localhostCertPem() = AppleTestCerts.readText(AppleTestCerts.requireGenerated("localhost.crt"))

    override fun unrelatedCaPem() = AppleTestCerts.readText(AppleTestCerts.path("client-a.crt"))

    override fun hostInterfaceAddresses() = appleHostInterfaceAddresses()

    /**
     * Skips only the two tests that touch the generated `localhost` identity, and only where it is
     * unreachable (see [AppleTestCerts.skippingWhenSimulatorLacksFixtures]); on macOS a missing fixture
     * is a hard failure.
     */
    override suspend fun wrapTestBody(block: suspend () -> Unit) =
        AppleTestCerts.skippingWhenSimulatorLacksFixtures(AppleQuicServerTests::class, block)
}
