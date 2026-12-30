@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.ditchoom.testsuite.quic

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.ServerCertificateConstraintSupport
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.serverCertificateConstraintSupport
import com.ditchoom.quic.trust.LeafPins
import com.ditchoom.quic.trust.PeerCertificate
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.quic.trust.PeerCertificateValidity
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.CertificateHashPinningFailure
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.tls.CertificateHash
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds

/**
 * Shared **W3C `serverCertificateHashes` leaf-hash pinning + certificate-constraint** test suite. Exercises the full
 * quiche-backend verifier end-to-end against a real loopback server: handshake (with `verify_peer` off under the
 * with [QuicCertificateCheck.PinnedOnly]), then the post-handshake `quiche_conn_peer_cert` read → SHA-256 →
 * compare → (once matched) the W3C constraint check (validity ≤ 14 days, currently valid, ECDSA P-256). A refused
 * server is [Untrusted] with [TrustFailure.Pin] naming the pin's own reason.
 *
 * Same 3-tier shape as the other suites: this commonMain abstract drives the tests against the build's
 * generated fixture matrix; per-platform subclasses resolve a fixture's TLS config + the expected pin
 * (the SHA-256 of that cert's leaf DER — computed independently of the impl under test: JVM via
 * `java.security`, Linux/Apple via the build-written `<fixture>.sha256` file).
 *
 * Fixtures (see the `generatePinnedW3cCerts` build task): `pinned` is the compliant accept cert (EC
 * P-256, 13-day); each violator isolates one constraint branch — `pinned-expired` (NotTemporallyValid),
 * `pinned-toolong` (ValidityPeriodTooLong), `pinned-rsa` (UnsupportedPublicKey). The day-precision
 * boundaries themselves are covered deterministically in `ServerCertificatePinConstraintsTests`.
 */
abstract class QuicCertificateHashPinningTestSuite {
    /** TLS identity for a named fixture (`pinned`, `pinned-expired`, `pinned-toolong`, `pinned-rsa`). */
    abstract fun fixtureTlsConfig(name: String): QuicTlsConfig

    /** The expected pin: SHA-256 of the named fixture's leaf certificate DER, as a [CertificateHash]. */
    abstract fun fixtureLeafHash(name: String): CertificateHash

    /** Platform hook for skip-on-missing-native-lib (JVM converts `UnsatisfiedLinkError` to a skip). */
    protected open suspend fun wrapTestBody(block: suspend () -> Unit): Unit = block()

    /**
     * Whether this platform enforces the W3C certificate constraints — driven by the modeled
     * [serverCertificateConstraintSupport] capability rather than a hand-maintained per-backend flag. The
     * constraint-reject tests are gated open on a [ServerCertificateConstraintSupport.Enforced] platform
     * and skipped on [ServerCertificateConstraintSupport.NoQuicEngine]. The accept + wrong-hash tests run regardless.
     *
     * Where that actually resolves today, per concrete member (there are four: JVM, Android, Linux,
     * Apple):
     *  - JVM/Android/Linux/macOS — `Enforced`, and the three cases execute end-to-end.
     *  - **iOS simulator** — `Enforced` too, so this gate opens, but every fixture test in the Apple
     *    member self-skips one step later for want of the build-generated `pinned*` fixtures, which the
     *    simulator's cwd cannot reach. Only the two generated-certificate cases, which need no fixture,
     *    run end-to-end there. See `AppleQuicCertificateHashPinningTests`.
     *  - tvOS/watchOS and JS/wasmJs — `NoQuicEngine`, and no member of this suite is compiled for them
     *    at all (`:quic` has no engine there), so this branch is a statement about the
     *    capability, not a run that happens.
     *
     * Returning `false` here does not skip — it **fails**. Every member of this suite is compiled only
     * for a backend that must enforce, so a `false` is a capability regression, and a regression that
     * reports green is precisely how #339 survived. See [runConstraintRejectTest].
     */
    protected open fun enforcesW3cConstraints(): Boolean = serverCertificateConstraintSupport is ServerCertificateConstraintSupport.Enforced

    /**
     * The concrete subclass's name (`JvmQuicCertificateHashPinningTests`, `AppleQuic…`, …) — the closest
     * thing this commonMain suite has to a platform label, used in the `[QUIC-PIN-CONSTRAINTS]` marker.
     * A property, not an inline `this::class`: inside [runQuicTest] the receiver is a `CoroutineScope`.
     */
    private val memberName: String?
        get() = this::class.simpleName

    private fun options() =
        QuicClientOptions.Default
            .withCertificateCheck(
                QuicCertificateCheck.Skipped,
            ).withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)

    /** A pin that does NOT match the server's leaf (32 zero bytes) — must be rejected. */
    private fun wrongHash(): CertificateHash {
        val buf = BufferFactory.deterministic().allocate(32.bytes)
        repeat(32) { buf.writeByte(0) }
        buf.resetForRead()
        return CertificateHash(buf)
    }

    /** Pinning the server's actual leaf-cert hash lets the connection establish (the pin is the trust check). */
    @Test
    fun acceptsMatchingLeafHash() =
        runQuicTest {
            wrapTestBody {
                val opts = options()
                withListener(fixtureTlsConfig("pinned"), opts) { listener ->
                    val handlerRan = CompletableDeferred<Unit>()
                    val serving = launch { listener.serve { handlerRan.complete(Unit) } }
                    try {
                        val pinned =
                            opts.withCertificateCheck(
                                QuicCertificateCheck.PinnedOnly.of(LeafPins.AnyOf.of(fixtureLeafHash("pinned"))),
                            )
                        // Connected == the leaf-hash pin verified AND the W3C constraints passed.
                        // The client holds its connection until the server's handler ran with it.
                        assertNull(
                            connectQuic(
                                Quiche,
                                Dial("127.0.0.1", listener.port),
                                TEST_ALPN,
                                pinned,
                                within(10.seconds.scaled),
                            ) { handlerRan.await() }
                                .failure(),
                        )
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    /**
     * Pinning a non-matching hash refuses the server: the connect answers [Untrusted] with a
     * [TrustFailure.Pin] carrying the HashMismatch it was, and the caller's block never runs.
     */
    @Test
    fun rejectsWrongLeafHash() =
        runQuicTest {
            wrapTestBody {
                val opts = options()
                withListener(fixtureTlsConfig("pinned"), opts) { listener ->
                    val serving = launch { listener.serve { } }
                    try {
                        assertRefused(
                            "a wrong pin",
                            listener.port.number,
                            opts.withCertificateCheck(QuicCertificateCheck.PinnedOnly.of(LeafPins.AnyOf.of(wrongHash()))),
                        ) { failure ->
                            val mismatch =
                                assertIs<CertificateHashPinningFailure.HashMismatch>(failure, "expected HashMismatch, got: $failure")
                            assertTrue(
                                mismatch.computedLeafHash.startsWith("sha-256:"),
                                "expected an algorithm-prefixed computed hash, got: ${mismatch.computedLeafHash}",
                            )
                        }
                    } finally {
                        serving.cancel()
                    }
                }
            }
        }

    /**
     * The WebTransport peer role: a certificate the engine mints at runtime, served through its PEM files, is accepted by
     * a client pinning [PeerCertificate.hash] with the W3C constraints enforced on it.
     * [rejectsExpiredGeneratedPeerCertificate] is the control proving those constraints were evaluated rather than skipped.
     */
    @Test
    fun acceptsGeneratedPeerCertificate() =
        runQuicTest {
            wrapTestBody {
                requireEnforced("generated peer certificate")
                generatedPeerCertificates().mint().use { cert ->
                    val opts = options()
                    cert.withIdentity { identity ->
                        withListener(QuicTlsConfig.of(identity), opts) { listener ->
                            val handlerRan = CompletableDeferred<Unit>()
                            val serving = launch { listener.serve { handlerRan.complete(Unit) } }
                            try {
                                val pinned = opts.withCertificateCheck(QuicCertificateCheck.PinnedOnly.of(LeafPins.AnyOf.of(cert.hash)))
                                // The client holds its connection until the server's handler ran with it.
                                val connect =
                                    connectQuic(
                                        Quiche,
                                        Dial("127.0.0.1", listener.port),
                                        TEST_ALPN,
                                        pinned,
                                        within(10.seconds.scaled),
                                    ) { handlerRan.await() }
                                if (connect.failure() != null) {
                                    fail(
                                        "[QUIC-PEER-CERT] $memberName: our own client refused $cert: $connect",
                                    )
                                }
                            } finally {
                                serving.cancel()
                            }
                        }
                    }
                }
            }
        }

    /** A generated certificate whose window has already closed is refused by the constraint check. */
    @Test
    fun rejectsExpiredGeneratedPeerCertificate() =
        runQuicTest {
            wrapTestBody {
                requireEnforced("expired generated peer certificate")
                val expiredStart = Clock.System.now() - PeerCertificateValidity.Maximum.duration - 1.days
                generatedPeerCertificates().mint(notBefore = expiredStart).use { cert ->
                    val opts = options()
                    cert.withIdentity { identity ->
                        withListener(QuicTlsConfig.of(identity), opts) { listener ->
                            val serving = launch { listener.serve { } }
                            try {
                                assertRefused(
                                    "$memberName: expired $cert",
                                    listener.port.number,
                                    opts.withCertificateCheck(QuicCertificateCheck.PinnedOnly.of(LeafPins.AnyOf.of(cert.hash))),
                                ) {
                                    assertIs<CertificateHashPinningFailure.NotTemporallyValid>(
                                        it,
                                        "expected NotTemporallyValid for $cert, got: $it",
                                    )
                                }
                            } finally {
                                serving.cancel()
                            }
                        }
                    }
                }
            }
        }

    /**
     * Connects to [port] with [pinned] and asserts the server was refused for the pin's own reason, which [expected] checks,
     * with the block never run.
     */
    private suspend fun assertRefused(
        case: String,
        port: Int,
        pinned: QuicClientOptions,
        expected: (CertificateHashPinningFailure) -> Unit,
    ) {
        var blockRan = false
        val connect = connectQuic(Quiche, Dial("127.0.0.1", port), TEST_ALPN, pinned, within(10.seconds.scaled)) { blockRan = true }
        val refused = assertIs<Untrusted>(connect.failure(), "$case must refuse the server")
        expected(assertIs<TrustFailure.Pin>(refused.why, "$case: refused by its pin").failure)
        assertEquals(false, blockRan, "$case: a refused server is never handed to the caller")
    }

    private fun generatedPeerCertificates(): PeerCertificateSupport.Available =
        when (val support = Quiche.peerCertificates) {
            is PeerCertificateSupport.Available -> support
            PeerCertificateSupport.Unavailable ->
                fail(
                    "[QUIC-PEER-CERT] $memberName: peerCertificates=$support. Every member of this suite runs " +
                        "on a quiche engine, which must mint WebTransport peer certificates.",
                )
        }

    private fun requireEnforced(case: String) {
        if (!enforcesW3cConstraints()) {
            fail(
                "[QUIC-PIN-CONSTRAINTS] DISARMED '$case' in $memberName: " +
                    "serverCertificateConstraintSupport=$serverCertificateConstraintSupport",
            )
        }
    }

    /** A pinned leaf whose hash matches but whose validity window is in the past (NotTemporallyValid). */
    @Test
    fun rejectsExpiredLeaf() =
        runConstraintRejectTest("pinned-expired") {
            assertIs<CertificateHashPinningFailure.NotTemporallyValid>(it, "expected NotTemporallyValid, got: $it")
        }

    /** A pinned leaf whose validity period exceeds 14 days (ValidityPeriodTooLong). */
    @Test
    fun rejectsOverlyLongValidityLeaf() =
        runConstraintRejectTest("pinned-toolong") {
            assertIs<CertificateHashPinningFailure.ValidityPeriodTooLong>(it, "expected ValidityPeriodTooLong, got: $it")
        }

    /** A pinned leaf with a non-ECDSA-P-256 (RSA) key (UnsupportedPublicKey). */
    @Test
    fun rejectsNonP256KeyLeaf() =
        runConstraintRejectTest("pinned-rsa") {
            assertIs<CertificateHashPinningFailure.UnsupportedPublicKey>(it, "expected UnsupportedPublicKey, got: $it")
        }

    /**
     * Drive a constraint-violation fixture end-to-end: the server presents [fixture] and the client pins that leaf's real
     * hash, so the hash matches and the W3C constraint check is the only thing that can refuse it; [expected] checks the
     * constraint the end names.
     *
     * A platform not enforcing the constraints **fails** here, loudly, with the concrete member and the capability value:
     * `kotlin.test` has no common skip, so an early return would read as a pass, and a silently disarmed security test is
     * how a platform once advertised `Enforced` while nothing enforced it.
     */
    private fun runConstraintRejectTest(
        fixture: String,
        expected: (CertificateHashPinningFailure) -> Unit,
    ) = runQuicTest {
        wrapTestBody {
            if (!enforcesW3cConstraints()) {
                fail(
                    "[QUIC-PIN-CONSTRAINTS] DISARMED '$fixture' in $memberName: " +
                        "enforcesW3cConstraints() returned false " +
                        "(serverCertificateConstraintSupport=$serverCertificateConstraintSupport). " +
                        "Every member of this suite runs on a backend that must enforce the W3C constraints, so this " +
                        "is a capability regression, not a skip. A backend that genuinely cannot enforce them must be " +
                        "removed from this suite deliberately — which is a reviewable change — rather than silently " +
                        "disarming these three security tests.",
                )
            }
            println(
                "[QUIC-PIN-CONSTRAINTS] running '$fixture' in $memberName: " +
                    "serverCertificateConstraintSupport=$serverCertificateConstraintSupport",
            )
            val opts = options()
            withListener(fixtureTlsConfig(fixture), opts) { listener ->
                val serving = launch { listener.serve { } }
                try {
                    assertRefused(
                        fixture,
                        listener.port.number,
                        opts.withCertificateCheck(QuicCertificateCheck.PinnedOnly.of(LeafPins.AnyOf.of(fixtureLeafHash(fixture)))),
                        expected,
                    )
                } finally {
                    serving.cancel()
                }
            }
        }
    }
}
