package com.ditchoom.tcp

import com.ditchoom.address.IpAddress
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.FailureKind
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.Resolution
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.assertFailsWithFailure
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.TlsVersion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * What each [CertificateCheck] accepts of a [startTrustedNameServer], reached by a name its certificate
 * does not hold ([OTHER_NAME], resolved to loopback), by a client that trusts that certificate and by one that does not.
 */
class HostnameCheckTests {
    private val chainAndName = CertificateCheck.Required.Default
    private val chainOnly = CertificateCheck.Required.Default.withHostnameCheck(HostnameCheck.Skipped)

    @Test
    fun aTrustedChainForAnotherNameIsRefusedWhenTheNameIsChecked() =
        serving { server ->
            trustingTheTestCertificate { trusted ->
                assertCertificateRefused { trusted.handshake(server, chainAndName) }
            }
        }

    @Test
    fun aTrustedChainForAnotherNameIsAcceptedWhenOnlyTheChainIsChecked() =
        serving { server ->
            trustingTheTestCertificate { trusted -> assertEquals(HandshakeSeen.Full, trusted.handshake(server, chainOnly)) }
        }

    @Test
    fun anUntrustedChainIsRefusedWhenOnlyTheChainIsChecked() =
        serving { server ->
            assertCertificateRefused { systemTrust.handshake(server, chainOnly) }
        }

    @Test
    fun anyChainForAnyNameIsAcceptedWhenNothingIsChecked() =
        serving { server ->
            trustingTheTestCertificate { trusted ->
                assertEquals(HandshakeSeen.Full, trusted.handshake(server, CertificateCheck.Skipped))
            }
        }

    @Test
    fun anUntrustedChainForAnyNameIsAcceptedWhenNothingIsChecked() =
        serving { server -> assertEquals(HandshakeSeen.Full, systemTrust.handshake(server, CertificateCheck.Skipped)) }

    /** Resuming skips the certificate: a session made without the name check is no use to a connection that checks it. */
    @Test
    fun aSessionMadeWithoutTheNameCheckIsNotResumedByOneThatChecksIt() =
        serving(resumed) { server ->
            trustingTheTestCertificate { trusted ->
                assertEquals(HandshakeSeen.Full, trusted.handshake(server, chainOnly))
                assertCertificateRefused { trusted.handshake(server, chainAndName) }
            }
        }

    /**
     * A DNS name that is no host name of RFC 952 (`a_b.test`, RFC 2181 section 11) is dialled with no check, and with the chain's check alone,
     * on every platform. When the name is checked too, what happens is the platform's ([underscoreNameCheckedBy]): its TLS library checks it as
     * any other name, or cannot take it and the connect ends before it dials.
     */
    @Test
    fun aNameWithAnUnderscoreIsConnectedToAndChecked() =
        serving { server ->
            trustingTheTestCertificate { trusted ->
                assertEquals(HandshakeSeen.Full, trusted.handshake(server, CertificateCheck.Skipped, UNDERSCORE_NAME))
                assertEquals(HandshakeSeen.Full, trusted.handshake(server, chainOnly, UNDERSCORE_NAME))
                when (underscoreNameCheckedBy()) {
                    UnderscoreName.CheckedAsAnyOther ->
                        assertCertificateRefused {
                            trusted.handshake(
                                server,
                                chainAndName,
                                UNDERSCORE_NAME,
                            )
                        }
                    UnderscoreName.RefusedBeforeDialing -> {
                        var resolved = 0
                        val config =
                            TcpConfig.client(
                                TransportConfig.Default
                                    .leaked()
                                    .withConnectTimeout(10.seconds)
                                    .withNameResolution(
                                        NameResolution.Via {
                                            resolved++
                                            Resolution.Resolved(listOf(IpAddress("127.0.0.1")))
                                        },
                                    ),
                                tls = TlsConfig.Default.withCertificateCheck(chainAndName),
                            )
                        val refused =
                            assertFailsWithFailure<TlsFault.ServerNameNotTaken> {
                                trusted
                                    .client(
                                        config,
                                    ).handshakeAs(UNDERSCORE_NAME, server.port)
                            }
                        assertEquals(UNDERSCORE_NAME, refused.name)
                        assertEquals(0, resolved, "nothing is resolved for a name the connect refuses")
                    }
                }
            }
        }

    /** [connect] fails for the server's certificate: the reason every platform's TLS refusal of one carries. */
    private suspend fun assertCertificateRefused(connect: suspend () -> HandshakeSeen) {
        val refused = assertFailsWithFailure<TransportFailure.Tls> { connect() }
        assertEquals<FailureKind>(FailureKind.notSecure, refused.kind, "$refused")
    }

    private suspend fun TestClients.handshake(
        server: SessionTlsServer,
        check: CertificateCheck,
        name: String = OTHER_NAME,
    ): HandshakeSeen = client(anyNameIsLoopback(TlsConfig.Default.withCertificateCheck(check))).handshakeAs(name, server.port)

    private val systemTrust = TestClients { TcpConnection.allocate(it) }

    private val resumed = if (reconnectsOver(TlsVersion.Tls13) == Reconnects.NotResumed) TlsVersion.Tls12 else TlsVersion.Tls13

    private fun serving(
        version: TlsVersion = TlsVersion.Tls13,
        block: suspend (SessionTlsServer) -> Unit,
    ) = runTestNoTimeSkipping(timeout = 60.seconds) {
        // A simulator with no trust daemon accepts any chain it cannot evaluate (NWHelpers.def), so a refusal means nothing there.
        if (cannotCheckTlsChainHere(HostnameCheckTests::class)) return@runTestNoTimeSkipping
        val server = startTrustedNameServer(version)
        try {
            block(server)
        } finally {
            server.close()
        }
    }

    private companion object {
        const val OTHER_NAME = "other.test"
        const val UNDERSCORE_NAME = "a_b.test"
    }
}

/** Makes a client socket with a config; what it trusts is its maker's. */
internal fun interface TestClients {
    fun client(config: TcpConfig): TcpClientConnection
}

/**
 * A [SessionTlsServer] presenting a certificate for `localhost` / `127.0.0.1` / `::1` that [trustingTheTestCertificate]'s
 * clients trust: [AlpnTestCertificate] where the platform's TLS accepts it as a server's.
 */
internal expect suspend fun startTrustedNameServer(version: TlsVersion): SessionTlsServer

/** Runs [block] with clients that trust [startTrustedNameServer]'s certificate as a root, and no other. */
internal expect suspend fun trustingTheTestCertificate(block: suspend (TestClients) -> Unit)

/** What a platform's TLS library does with a name that is no host name of RFC 952 when the certificate has to be checked against it. */
internal enum class UnderscoreName {
    /** It checks the certificate against the name as against any other. */
    CheckedAsAnyOther,

    /** It takes no such name as a server name (the JVM's `SNIHostName` and name check): the connect ends before anything is dialled. */
    RefusedBeforeDialing,
}

internal expect fun underscoreNameCheckedBy(): UnderscoreName
