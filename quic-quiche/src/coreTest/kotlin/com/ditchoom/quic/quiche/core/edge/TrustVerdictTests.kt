package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.EarlyDataRule
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.SystemTrust
import com.ditchoom.quic.quiche.TrustTestMaterial
import com.ditchoom.quic.quiche.certificatesNamed
import com.ditchoom.quic.quiche.core.life.ServerCheckedBy
import com.ditchoom.quic.quiche.resolveVerifyPeer
import com.ditchoom.quic.quiche.verifiersOf
import com.ditchoom.quic.session.QuicSessionTicketKeys
import com.ditchoom.testkit.fixtures.emptyIdentity
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.transport.tls.ChainJudge
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.KeyPin
import com.ditchoom.transport.tls.KeyPins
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

    /** No check of the table is refused: each is made whole, here or in [CertificateCheckTable]'s runs. */
    @Test
    fun everyCheckIsMade() {
        for (row in CertificateCheckTable.rows()) {
            assertIs<OptionVerdict.Honoured>(of { withCertificateCheck(row.check) }, row.name)
        }
    }

    private val rootsOfTheSystem = SystemTrust.Roots { _, _, _ -> }
    private val judgeOfTheSystem =
        SystemTrust.Judge {
            _,
            _,
            _,
            ->
            ChainJudge { _, _ -> fail("no chain is judged by a verdict on options") }
        }

    private fun serving(
        auth: ClientAuth,
        system: SystemTrust,
        options: QuicServerOptions = QuicServerOptions.Default.forServer(),
        config: QuicTlsConfig = tls,
    ): OptionVerdict = serverVerdictOn(options, config.withClientAuth(auth), system)

    /** A server takes its own authorities beside the system's, where its trust is a list of roots and where it judges a chain after the handshake. */
    @Test
    fun aServersRootsBesideTheSystemsAreHonouredWhateverTheSystemsTrustIs() {
        val beside = TrustedRoots.systemAnd(TrustTestMaterial.NAMED_CERT.toReadBuffer()).getOrElse { fail("$it") }
        for (system in listOf(rootsOfTheSystem, judgeOfTheSystem)) {
            for (auth in listOf(ClientAuth.Required(beside), ClientAuth.Optional(beside))) {
                assertIs<OptionVerdict.Honoured>(serving(auth, system), "$auth on $system")
            }
        }
        // This platform's own, whichever it is.
        assertIs<OptionVerdict.Honoured>(serving(ClientAuth.Required(beside)))
        assertIs<OptionVerdict.Honoured>(serving(ClientAuth.Optional(beside)))
    }

    /** What a judge answers only after the handshake carries no ticket and no early data, whether a certificate is required or only asked for. */
    @Test
    fun aServerWhoseClientsAreJudgedAfterTheHandshakeAcceptsNoEarlyDataAndSharesNoTicketKeys() {
        val beside = TrustedRoots.systemAnd(TrustTestMaterial.NAMED_CERT.toReadBuffer()).getOrElse { fail("$it") }
        val early = QuicServerOptions.Default.forServer().withEarlyDataRule(EarlyDataRule.Accepted)
        val shared =
            tls.withSessionTicketKeys(
                QuicSessionTicketKeys.Shared("k".repeat(QuicSessionTicketKeys.Shared.KEY_BYTES).toReadBuffer()),
            )
        for (auth in listOf(ClientAuth.Required(beside), ClientAuth.Optional(beside))) {
            assertEquals<QuicRefusal>(
                QuicRefusal.Option.ClientAuth.FreshHandshakeRequired,
                refusalOf(serving(auth, judgeOfTheSystem, early)),
                "$auth: early data",
            )
            assertEquals<QuicRefusal>(
                QuicRefusal.Option.ClientAuth.FreshHandshakeRequired,
                refusalOf(serving(auth, judgeOfTheSystem, config = shared)),
                "$auth: shared ticket keys",
            )
        }
        // Where BoringSSL judges, a certificate that is only asked for may resume, as before.
        assertIs<OptionVerdict.Honoured>(serving(ClientAuth.Optional(beside), rootsOfTheSystem, early))
        assertEquals<QuicRefusal>(
            QuicRefusal.Option.ClientAuth.FreshHandshakeRequired,
            refusalOf(serving(ClientAuth.Required(beside), rootsOfTheSystem, early)),
        )
        assertIs<OptionVerdict.Honoured>(serving(ClientAuth.Optional(anchors), judgeOfTheSystem))
    }

    /** Which checks let the client show a certificate: those that are made whole before it leaves. */
    @Test
    fun aClientShowsACertificateOnlyWhereTheWholeCheckIsMadeBefore() {
        val key = KeyPins.of(KeyPin.ofDigest("k".repeat(32).toReadBuffer()))
        val verifier = ServerCertVerifier { ServerCertVerdict.Trusted }
        val before = listOf(own, own.withPins(key), CertificateCheck.PinnedKey.of(key))
        val after =
            listOf(
                own.withVerifiers(listOf(verifier)),
                CertificateCheck.PinnedKey.of(key).withVerifiers(listOf(verifier)),
                CertificateCheck.ShortLivedCertificate.of(hash),
            )
        for (check in before + after) {
            val verdict = of { withCertificateCheck(check).withClientIdentity(emptyIdentity()) }
            if (check in before) {
                assertIs<OptionVerdict.Honoured>(verdict, "$check")
            } else {
                assertEquals<QuicRefusal>(QuicRefusal.Option.ClientAuth.ServerVerificationRequired, refusalOf(verdict), "$check")
            }
        }
    }

    @Test
    fun neitherClientCertificateModeUsesTheSystemStoreAlone() {
        for (system in listOf(rootsOfTheSystem, judgeOfTheSystem)) {
            for (auth in listOf(ClientAuth.Required(TrustedRoots.System), ClientAuth.Optional(TrustedRoots.System))) {
                assertEquals<QuicRefusal>(
                    QuicRefusal.Option.ClientAuth.SystemTrustNotUsed,
                    refusalOf(serving(auth, system)),
                    "$auth on $system",
                )
            }
        }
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
