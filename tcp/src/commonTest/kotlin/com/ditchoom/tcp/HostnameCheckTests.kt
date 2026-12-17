package com.ditchoom.tcp

import com.ditchoom.transport.CertificateCheck
import com.ditchoom.transport.ConnectionFailureReason
import com.ditchoom.transport.HostnameCheck
import com.ditchoom.transport.SSLSocketException
import com.ditchoom.transport.TcpClientConnection
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.TlsConfig
import com.ditchoom.transport.TlsVersion
import com.ditchoom.transport.TransportConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

/**
 * What each [CertificateCheck] accepts of a [startTrustedNameServer], reached by a name its certificate
 * does not hold ([OTHER_NAME], resolved to loopback), by a client that trusts that certificate and by one that does not.
 */
class HostnameCheckTests {
    private val chainAndName = CertificateCheck.Required(HostnameCheck.Required)
    private val chainOnly = CertificateCheck.Required(HostnameCheck.Skipped)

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

    /** [connect] fails for the server's certificate: the reason every platform's TLS refusal of one carries. */
    private suspend fun assertCertificateRefused(connect: suspend () -> HandshakeSeen) {
        val refused = assertFailsWith<SSLSocketException> { connect() }
        assertEquals<ConnectionFailureReason>(ConnectionFailureReason.TlsBadCertificate, refused.reason, "$refused")
    }

    private suspend fun TestClients.handshake(
        server: SessionTlsServer,
        check: CertificateCheck,
    ): HandshakeSeen = client(anyNameIsLoopback(TlsConfig.Default.withCertificateCheck(check))).handshakeAs(OTHER_NAME, server.port)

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
    }
}

/** Makes a client socket with a config; what it trusts is its maker's. */
internal fun interface TestClients {
    fun client(config: TransportConfig): TcpClientConnection
}

/**
 * A [SessionTlsServer] presenting a certificate for `localhost` / `127.0.0.1` / `::1` that [trustingTheTestCertificate]'s
 * clients trust: [AlpnTestCertificate] where the platform's TLS accepts it as a server's.
 */
internal expect suspend fun startTrustedNameServer(version: TlsVersion): SessionTlsServer

/** Runs [block] with clients that trust [startTrustedNameServer]'s certificate as a root, and no other. */
internal expect suspend fun trustingTheTestCertificate(block: suspend (TestClients) -> Unit)
