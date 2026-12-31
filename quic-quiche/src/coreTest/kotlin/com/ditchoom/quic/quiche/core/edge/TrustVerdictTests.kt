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
import com.ditchoom.quic.quiche.TrustTestMaterial
import com.ditchoom.quic.quiche.certificatesNamed
import com.ditchoom.quic.quiche.core.life.ServerCheckedBy
import com.ditchoom.quic.quiche.resolveVerifyPeer
import com.ditchoom.quic.quiche.verifiersOf
import com.ditchoom.testkit.fixtures.emptyIdentity
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.ServerCertVerdict
import com.ditchoom.transport.tls.ServerCertVerifier
import com.ditchoom.transport.tls.TrustedRoots
import com.ditchoom.trusttable.CertificateCheckTable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.fail

/** What the words of trust ask for is done or refused, typed: a check is never quietly weaker than the one asked for. */
class TrustVerdictTests {
    private val anchors = TrustedRoots.only(TrustTestMaterial.NAMED_CERT.toReadBuffer()).getOrElse { fail("$it") }
    private val own = CertificateCheck.Required.Default.withRoots(anchors)
    private val hash = CertificateHash.sha256("x".repeat(32).toReadBuffer()).getOrElse { error("$it") }
    private val tls = QuicTlsConfig.of(emptyIdentity())

    private fun refusalOf(verdict: OptionVerdict): QuicRefusal = assertIs<OptionVerdict.Refused>(verdict).refusal

    private fun of(change: QuicClientOptions.() -> QuicClientOptions): OptionVerdict = verdictOn(QuicClientOptions.Default.change())

    private fun serving(auth: ClientAuth): OptionVerdict = serverVerdictOn(QuicServerOptions.Default.forServer(), tls.withClientAuth(auth))

    @Test
    fun theChecksThereAreAreHonoured() {
        assertIs<OptionVerdict.Honoured>(of { this })
        assertIs<OptionVerdict.Honoured>(of { withCertificateCheck(CertificateCheck.Skipped) })
        assertIs<OptionVerdict.Honoured>(of { withCertificateCheck(own) })
        assertIs<OptionVerdict.Honoured>(serving(ClientAuth.None))
        assertIs<OptionVerdict.Honoured>(serving(ClientAuth.Optional(anchors)))
        assertIs<OptionVerdict.Honoured>(serving(ClientAuth.Required(anchors)))
    }

    /** What the engine cannot make is refused, and never made in part. The list gets shorter as it is built, and is empty before a release. */
    @Test
    fun whatIsNotBuiltIsRefusedAndNothingElse() {
        val list =
            setOf(
                "own beside the system",
                "no name check",
                "a pin beside a chain",
                "a pin beside own roots and the system's",
                "the authority's key as a pin",
                "a pinned key",
                "the pinned keys of an expired and a self-signed one",
                "a pinned key and a verifier",
            )
        val refused =
            CertificateCheckTable.rows().filter { row ->
                when (val verdict = of { withCertificateCheck(row.check) }) {
                    is OptionVerdict.Honoured -> false
                    is OptionVerdict.Refused -> verdict.refusal == QuicRefusal.Option.Trust.NotBuiltYet
                }
            }
        assertEquals(list, refused.map { it.name }.toSet())
    }

    @Test
    fun neitherClientCertificateModeUsesTheSystemStore() {
        assertEquals<QuicRefusal>(
            QuicRefusal.Option.ClientAuth.SystemTrustNotUsed,
            refusalOf(serving(ClientAuth.Required(TrustedRoots.System))),
        )
        assertEquals<QuicRefusal>(
            QuicRefusal.Option.ClientAuth.SystemTrustNotUsed,
            refusalOf(serving(ClientAuth.Optional(TrustedRoots.System))),
        )
    }

    /** Every case and what it has quiche check: a chain exactly where one was asked for, and nothing only for [CertificateCheck.Skipped]. */
    @Test
    fun aChainIsCheckedExactlyWhereOneIsAskedFor() {
        val verifier = ServerCertVerifier { ServerCertVerdict.Trusted }
        val chain = listOf(CertificateCheck.Required.Default, own, own.withVerifiers(listOf(verifier)))
        val noChain = listOf(CertificateCheck.ShortLivedCertificate.of(hash), CertificateCheck.VerifiersOnly.of(verifier))
        for (check in chain + noChain) {
            val options = QuicClientOptions.Default.withCertificateCheck(check)
            assertIs<OptionVerdict.Honoured>(verdictOn(options))
            assertEquals(check in chain, resolveVerifyPeer(options), "$check")
            assertNotEquals(ServerCheckedBy.Nobody, checkedBy(options), "$check")
        }
        val unchecked = QuicClientOptions.Default.withCertificateCheck(CertificateCheck.Skipped)
        assertFalse(resolveVerifyPeer(unchecked))
        assertEquals(ServerCheckedBy.Nobody, checkedBy(unchecked))
        // With roots of its own and nothing beside them a chain is TLS's to check on every platform; a pin or a verifier is the connect's.
        assertEquals(ServerCheckedBy.Tls, checkedBy(QuicClientOptions.Default.withCertificateCheck(own)))
        for (check in noChain + own.withVerifiers(listOf(verifier))) {
            assertEquals(ServerCheckedBy.TheConnect, checkedBy(QuicClientOptions.Default.withCertificateCheck(check)), "$check")
        }
        // A session's hashes are looked at beside every check, also beside none.
        for (check in chain + noChain + CertificateCheck.Skipped) {
            val beside = QuicClientOptions.Default.withCertificateCheck(check).withSessionHashes(listOf(hash))
            assertEquals(ServerCheckedBy.TheConnect, checkedBy(beside), "$check")
            assertEquals(listOf(hash), certificatesNamed(beside).last())
        }
        assertEquals(listOf(verifier), verifiersOf(QuicClientOptions.Default.withCertificateCheck(own.withVerifiers(listOf(verifier)))))
    }

    private fun checkedBy(options: QuicClientOptions) = serverCheckedBy(options, chainSourceOf(options, BufferFactory.deterministic()))
}
