package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.fromHexString
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.checkServerCertificatePinConstraints
import com.ditchoom.quic.serverCertificateConstraintSupport
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testshared.pathOf
import com.ditchoom.testsuite.quic.QuicCertificateHashPinningTestSuite
import com.ditchoom.transport.tls.CertificateHash

/**
 * Apple K/Native member of [QuicCertificateHashPinningTestSuite] — the Apple counterpart of
 * [JvmQuicCertificateHashPinningTests], [LinuxQuicCertificateHashPinningTests] and
 * `AndroidQuicCertificateHashPinningTests` (issue #296). Exercises the W3C `serverCertificateHashes`
 * leaf-hash pin end-to-end against a real loopback server, plus (where the platform enforces them) the
 * certificate constraints.
 *
 * **Where these tests execute.** The five fixture tests need a build-generated `pinned*` fixture; the
 * two generated-certificate tests (`acceptsGeneratedPeerCertificate`,
 * `rejectsExpiredGeneratedPeerCertificate`) mint their certificate at runtime and need none. All seven
 * run on macosArm64 (cwd = the module dir) and on the iOS simulator, which reads the fixtures from the
 * `testcerts/` directory the root build exports by absolute path (see [AppleTestCerts]).
 *
 * [serverCertificateConstraintSupport] reports `Enforced` for iOS **by construction**, because
 * enforcement lives entirely in code iOS compiles and links identically to macOS — `WithQuicConnection.apple.kt` (shared `appleMain`) passes
 * [parsePinnedLeafFieldsDer], and the parser plus [checkServerCertificatePinConstraints] are commonMain.
 * Parser-level coverage beside these end-to-end cases: `PinnedLeafFieldsDerTests` (frozen positive/hostile
 * vectors, commonTest) and [AppleMozillaCaDerParseTest] (121 real Mozilla roots, hermetic).
 *
 * The constraint-reject cases are gated by the suite's own modeled capability —
 * `enforcesW3cConstraints()` reads [serverCertificateConstraintSupport] — and this member deliberately
 * does **not** override that gate. Wiring it up is what found issue #339: macOS advertised `Enforced`
 * while the Apple connect path still passed `parseLeafFields = null`, so on macOS those three cases
 * connected successfully instead of throwing. The gap is closed: the Apple connect path now passes the
 * shared [parsePinnedLeafFieldsDer] walk, and the three cases re-armed on macOS through that capability
 * with no edit here — the point of driving the gate off a modeled value rather than a hand-maintained
 * flag. A skip is announced (`[QUIC-PIN-CONSTRAINTS]` / a `simulator-lacks-fixtures` skip marker), never a silent pass.
 *
 * The expected pin is read from the build-written `<fixture>.sha256` rather than hard-coded, so it can
 * never drift from a regenerated fixture — and it is computed by `java.security` in the build, an
 * implementation independent of the SHA-256 + DER walk under test here.
 */
class AppleQuicCertificateHashPinningTests : QuicCertificateHashPinningTestSuite() {
    override fun fixtureTlsConfig(name: String) =
        QuicTlsConfig.of(
            pemIdentity(pathOf(AppleTestCerts.requireGenerated("$name.crt")), pathOf(AppleTestCerts.requireGenerated("$name.key"))),
        )

    override fun fixtureLeafHash(name: String): CertificateHash {
        val hex = AppleTestCerts.readText(AppleTestCerts.requireGenerated("$name.sha256")).trim()
        return CertificateHash.sha256(BufferFactory.deterministic().fromHexString(hex)).fold({ it }, { error("$it") })
    }

    /**
     * Skips a fixture test only where the generated `pinned*` fixtures are unreachable (see
     * [AppleTestCerts.skippingWhenSimulatorLacksFixtures]); on macOS a missing fixture is a hard failure.
     */
    override suspend fun wrapTestBody(block: suspend () -> Unit) =
        AppleTestCerts.skippingWhenSimulatorLacksFixtures(AppleQuicCertificateHashPinningTests::class, block)
}
