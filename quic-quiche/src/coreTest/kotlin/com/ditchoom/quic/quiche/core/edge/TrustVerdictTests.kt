package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.CertificateHashVerification
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.RootsHere
import com.ditchoom.quic.quiche.rootsHere
import com.ditchoom.quic.trust.AppleTrustSource
import com.ditchoom.testkit.fixtures.emptyIdentity
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.ClientTrust
import com.ditchoom.transport.tls.HostnameCheck
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** What the words of trust ask for is done or refused, typed: a check is never quietly weaker than the one asked for. */
class TrustVerdictTests {
    private val anchors = ClientTrust.Anchors("-----BEGIN CERTIFICATE-----\nAA==\n-----END CERTIFICATE-----\n".toReadBuffer())
    private val nothing = ClientTrust.Anchors("-----BEGIN PRIVATE KEY-----\nAA==\n-----END PRIVATE KEY-----\n".toReadBuffer())
    private val tls = QuicTlsConfig.of(emptyIdentity())

    private fun refusalOf(verdict: OptionVerdict): QuicRefusal = assertIs<OptionVerdict.Refused>(verdict).refusal

    private fun of(change: QuicOptions.() -> QuicOptions): OptionVerdict = verdictOn(QuicOptions.Default.change())

    private fun serving(auth: ClientAuth): OptionVerdict = serverVerdictOn(QuicOptions.Default, tls.withClientAuth(auth))

    @Test
    fun theChecksThereAreAreHonoured() {
        assertIs<OptionVerdict.Honoured>(of { this })
        assertIs<OptionVerdict.Honoured>(of { withCertificateCheck(CertificateCheck.Skipped) })
        assertIs<OptionVerdict.Honoured>(of { withTrust(anchors) })
        assertIs<OptionVerdict.Honoured>(serving(ClientAuth.None))
        assertIs<OptionVerdict.Honoured>(serving(ClientAuth.Optional(anchors)))
        assertIs<OptionVerdict.Honoured>(serving(ClientAuth.Required(anchors)))
    }

    @Test
    fun aCheckWithoutTheNameIsRefused() {
        val nameless = CertificateCheck.Required(HostnameCheck.Skipped)
        assertEquals<QuicRefusal>(QuicRefusal.Option.Trust.NameAlwaysChecked, refusalOf(of { withCertificateCheck(nameless) }))
        assertEquals<QuicRefusal>(
            QuicRefusal.Option.Trust.NameAlwaysChecked,
            refusalOf(of { withCertificateCheck(nameless).withTrust(anchors) }),
        )
    }

    /** The system's roots would take the place of anchors that are none. */
    @Test
    fun anchorsWithNoCertificateAreRefusedOnBothSides() {
        assertEquals<QuicRefusal>(QuicRefusal.Option.Trust.NoCertificate, refusalOf(of { withTrust(nothing) }))
        assertEquals<QuicRefusal>(
            QuicRefusal.Option.Trust.NoCertificate,
            refusalOf(of { withCertificateCheck(CertificateCheck.Skipped).withTrust(nothing) }),
        )
        assertEquals<QuicRefusal>(QuicRefusal.Option.Trust.NoCertificate, refusalOf(serving(ClientAuth.Optional(nothing))))
        assertEquals<QuicRefusal>(QuicRefusal.Option.Trust.NoCertificate, refusalOf(serving(ClientAuth.Required(nothing))))
    }

    /** Before, a server read its clients' authorities out of its options: a server that still sets them there must not serve everybody. */
    @Test
    fun aServersOptionsNameNoAuthorities() =
        assertEquals<QuicRefusal>(
            QuicRefusal.Option.Trust.SetOnAServer,
            refusalOf(serverVerdictOn(QuicOptions.Default.withTrust(anchors), tls)),
        )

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

    @Test
    fun theBundledRootsAreRefusedWhereThereAreNone() {
        val bundled = of { withAppleTrustSource(AppleTrustSource.BundledMozillaRoots) }
        if (rootsHere == RootsHere.SystemOrBundled) {
            assertIs<OptionVerdict.Honoured>(bundled)
        } else {
            assertEquals<QuicRefusal>(QuicRefusal.Option.Trust.BundledRootsNotUsed, refusalOf(bundled))
        }
        assertEquals<QuicRefusal>(
            QuicRefusal.Option.Trust.BundledRootsNotUsed,
            refusalOf(of { withAppleTrustSource(AppleTrustSource.BundledMozillaRoots).withTrust(anchors) }),
        )
    }

    /** Before, the hash alone was checked and what the anchors asked for was dropped without a word. */
    @Test
    fun rootsBesideAPinnedHashThatAloneDecidesAreRefused() {
        val hash = CertificateHash.sha256("x".repeat(32).toReadBuffer()).getOrElse { error("$it") }
        val pinned = QuicOptions.Default.withServerCertificateHashes(listOf(hash))
        val both = pinned.withCertificateHashVerification(CertificateHashVerification.RequireBoth)
        assertIs<OptionVerdict.Honoured>(verdictOn(pinned))
        assertIs<OptionVerdict.Honoured>(verdictOn(both.withTrust(anchors)))
        assertEquals<QuicRefusal>(QuicRefusal.Option.Trust.AnchorsNotUsed, refusalOf(verdictOn(pinned.withTrust(anchors))))
        val bundled = pinned.withAppleTrustSource(AppleTrustSource.BundledMozillaRoots)
        assertEquals<QuicRefusal>(QuicRefusal.Option.Trust.BundledRootsNotUsed, refusalOf(verdictOn(bundled)))
    }
}
