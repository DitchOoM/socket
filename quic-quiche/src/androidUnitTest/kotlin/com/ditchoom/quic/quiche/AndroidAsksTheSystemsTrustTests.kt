package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.core.edge.OptionVerdict
import com.ditchoom.quic.quiche.core.edge.serverVerdictOn
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.ChainRole
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.SystemTrustVerdict
import com.ditchoom.transport.tls.TlsIdentity
import com.ditchoom.transport.tls.TrustedRoots
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail

/** On Android the system's trust is asked about a chain itself; roots of the caller's own stay BoringSSL's. */
class AndroidAsksTheSystemsTrustTests {
    @Test
    fun theDefaultOptionsAskTheSystem() {
        assertIs<SystemTrust.Judge>(systemTrust)
        assertIs<PlatformChainTrust.AfterHandshake>(platformChainTrust(QuicClientOptions.Default))
    }

    @Test
    fun rootsOfTheCallersOwnAreCheckedInTheHandshake() {
        assertIs<PlatformChainTrust.InHandshake>(
            platformChainTrust(
                QuicClientOptions.Default.withCertificateCheck(
                    CertificateCheck.Required.Default.withRoots(
                        TrustedRoots.only(TrustTestMaterial.NAMED_CERT.toReadBuffer()).getOrElse { fail("$it") },
                    ),
                ),
            ),
        )
    }

    /** Where the system only judges a chain, a server's own authorities beside it are honoured, and the system alone is still refused. */
    @Test
    fun aServerAsksForClientCertificatesAgainstItsOwnAuthoritiesBesideTheSystems() {
        val tls = QuicTlsConfig.of(TlsIdentity.Pem(TrustTestMaterial.NAMED_CERT.toReadBuffer(), TrustTestMaterial.NAMED_KEY.toReadBuffer()))
        val beside = TrustedRoots.systemAnd(TrustTestMaterial.OTHER_CERT.toReadBuffer()).getOrElse { fail("$it") }
        for (auth in listOf(ClientAuth.Required(beside), ClientAuth.Optional(beside))) {
            assertIs<OptionVerdict.Honoured>(serverVerdictOn(QuicServerOptions.Default.forServer(), tls.withClientAuth(auth)), "$auth")
        }
        for (auth in listOf(ClientAuth.Required(TrustedRoots.System), ClientAuth.Optional(TrustedRoots.System))) {
            val verdict = serverVerdictOn(QuicServerOptions.Default.forServer(), tls.withClientAuth(auth))
            assertEquals<QuicRefusal>(
                QuicRefusal.Option.ClientAuth.SystemTrustNotUsed,
                assertIs<OptionVerdict.Refused>(verdict).refusal,
                "$auth",
            )
        }
    }

    /** The system's trust manager, asked as a client's: the server's own authority vouches for its client, a stranger's chain is refused. */
    @Test
    fun theSystemsTrustManagerJudgesAClientsChainBesideTheServersOwnAuthorities() {
        recordedBlocking {
            val judge =
                assertIs<SystemTrust.Judge>(
                    systemTrust,
                ).over(listOf(TrustTestMaterial.OTHER_CERT), HostnameCheck.Skipped, ChainRole.Client)
            assertIs<SystemTrustVerdict.Trusted>(judge.judge("", chainOf(TrustTestMaterial.OTHER_CERT)))
            assertIs<SystemTrustVerdict.Refused>(judge.judge("", chainOf(TrustTestMaterial.NAMED_CERT)))
        }
    }

    private fun chainOf(pem: String) =
        listOf(
            BufferFactory.managed().wrap(
                Base64.Mime.decode(pem.substringAfter("-----BEGIN CERTIFICATE-----").substringBefore("-----END CERTIFICATE-----")),
            ),
        )
}
