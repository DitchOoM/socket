package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.core.life.ServerCheckedBy
import com.ditchoom.quic.quiche.pinnedLeaves
import com.ditchoom.quic.quiche.resolveVerifyPeer
import com.ditchoom.quic.quiche.verifiersOf
import com.ditchoom.quic.trust.LeafPins
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.trust.ServerCertVerdict
import com.ditchoom.quic.trust.ServerCertVerifier
import com.ditchoom.testkit.fixtures.emptyIdentity
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.ClientTrust
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

/** What the words of trust ask for is done or refused, typed: a check is never quietly weaker than the one asked for. */
class TrustVerdictTests {
    private val anchors = ClientTrust.Anchors("-----BEGIN CERTIFICATE-----\nAA==\n-----END CERTIFICATE-----\n".toReadBuffer())
    private val nothing = ClientTrust.Anchors("-----BEGIN PRIVATE KEY-----\nAA==\n-----END PRIVATE KEY-----\n".toReadBuffer())
    private val own = QuicCertificateCheck.Required.Default.withRoots(anchors)
    private val none = QuicCertificateCheck.Required.Default.withRoots(nothing)
    private val hash = CertificateHash.sha256("x".repeat(32).toReadBuffer()).getOrElse { error("$it") }
    private val tls = QuicTlsConfig.of(emptyIdentity())

    private fun refusalOf(verdict: OptionVerdict): QuicRefusal = assertIs<OptionVerdict.Refused>(verdict).refusal

    private fun of(change: QuicClientOptions.() -> QuicClientOptions): OptionVerdict = verdictOn(QuicClientOptions.Default.change())

    private fun serving(auth: ClientAuth): OptionVerdict = serverVerdictOn(QuicServerOptions.Default.forServer(), tls.withClientAuth(auth))

    @Test
    fun theChecksThereAreAreHonoured() {
        assertIs<OptionVerdict.Honoured>(of { this })
        assertIs<OptionVerdict.Honoured>(of { withCertificateCheck(QuicCertificateCheck.Skipped) })
        assertIs<OptionVerdict.Honoured>(of { withCertificateCheck(own) })
        assertIs<OptionVerdict.Honoured>(serving(ClientAuth.None))
        assertIs<OptionVerdict.Honoured>(serving(ClientAuth.Optional(anchors)))
        assertIs<OptionVerdict.Honoured>(serving(ClientAuth.Required(anchors)))
    }

    /** The system's roots would take the place of anchors that are none. */
    @Test
    fun anchorsWithNoCertificateAreRefusedOnBothSides() {
        assertEquals<QuicRefusal>(QuicRefusal.Option.Trust.NoCertificate, refusalOf(of { withCertificateCheck(none) }))
        assertEquals<QuicRefusal>(QuicRefusal.Option.Trust.NoCertificate, refusalOf(serving(ClientAuth.Optional(nothing))))
        assertEquals<QuicRefusal>(QuicRefusal.Option.Trust.NoCertificate, refusalOf(serving(ClientAuth.Required(nothing))))
    }

    @Test
    fun neitherClientCertificateModeUsesTheSystemStore() {
        assertEquals<QuicRefusal>(
            QuicRefusal.Option.ClientAuth.SystemTrustNotUsed,
            refusalOf(serving(ClientAuth.Required(ClientTrust.System))),
        )
        assertEquals<QuicRefusal>(
            QuicRefusal.Option.ClientAuth.SystemTrustNotUsed,
            refusalOf(serving(ClientAuth.Optional(ClientTrust.System))),
        )
    }

    /** Every case and what it has quiche check: a chain exactly where one was asked for, and nothing only for [QuicCertificateCheck.Skipped]. */
    @Test
    fun aChainIsCheckedExactlyWhereOneIsAskedFor() {
        val pins = LeafPins.AnyOf.of(hash)
        val verifier = ServerCertVerifier { ServerCertVerdict.Trusted }
        val chain = listOf(QuicCertificateCheck.Required.Default, own, own.withPins(pins), own.withVerifiers(listOf(verifier)))
        val noChain = listOf(QuicCertificateCheck.PinnedOnly.of(pins), QuicCertificateCheck.VerifiersOnly.of(verifier))
        for (check in chain + noChain) {
            val options = QuicClientOptions.Default.withCertificateCheck(check)
            assertIs<OptionVerdict.Honoured>(verdictOn(options))
            assertEquals(check in chain, resolveVerifyPeer(options), "$check")
            assertNotEquals(ServerCheckedBy.Nobody, checkedBy(options), "$check")
        }
        val unchecked = QuicClientOptions.Default.withCertificateCheck(QuicCertificateCheck.Skipped)
        assertFalse(resolveVerifyPeer(unchecked))
        assertEquals(ServerCheckedBy.Nobody, checkedBy(unchecked))
        // With roots of its own and nothing beside them a chain is TLS's to check on every platform; a pin or a verifier is the connect's.
        assertEquals(ServerCheckedBy.Tls, checkedBy(QuicClientOptions.Default.withCertificateCheck(own)))
        for (check in noChain + own.withPins(pins) + own.withVerifiers(listOf(verifier))) {
            assertEquals(ServerCheckedBy.TheConnect, checkedBy(QuicClientOptions.Default.withCertificateCheck(check)), "$check")
        }
        assertEquals(listOf(hash), pinnedLeaves(QuicClientOptions.Default.withCertificateCheck(own.withPins(pins))))
        assertEquals(listOf(verifier), verifiersOf(QuicClientOptions.Default.withCertificateCheck(own.withVerifiers(listOf(verifier)))))
    }

    private fun checkedBy(options: QuicClientOptions) = serverCheckedBy(options, chainSourceOf(options, BufferFactory.deterministic()))
}
