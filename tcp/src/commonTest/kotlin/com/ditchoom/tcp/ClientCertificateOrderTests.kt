package com.ditchoom.tcp

import com.ditchoom.outcome.FailureKind
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.assertFailsWithFailure
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.TlsVersion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A client certificate ([TlsConfig.withClientIdentity]) goes only to a server that passed the whole check. The server asks for one and says what it
 * had seen when the connection ended, so nothing here waits for a time. The server of the first two tests must not see it; the same server, with nothing wrong, must.
 */
class ClientCertificateOrderTests {
    @Test
    fun aServerWithAnUntrustedChainSeesNoClientCertificate() =
        eachVersion { version, server ->
            assertRefusedUnseen(version, server) { systemTrust.handshake(server, "localhost") }
        }

    @Test
    fun aServerWithAnotherNameSeesNoClientCertificate() =
        eachVersion { version, server ->
            trustingTheTestCertificate { trusted ->
                assertRefusedUnseen(version, server) { trusted.handshake(server, "other.test") }
            }
        }

    /** The control: the server of the tests above does see a certificate that is sent. */
    @Test
    fun aServerThatPassesTheCheckSeesTheClientCertificate() =
        eachVersion { version, server ->
            trustingTheTestCertificate { trusted ->
                if (offeredOver(version)) {
                    assertEquals(HandshakeSeen.Full, trusted.handshake(server, "localhost"))
                    assertEquals(ClientCertificateSeen.Presented, server.nextEnded(), "$version")
                } else {
                    assertRefusedUnseen(version, server) { trusted.handshake(server, "localhost") }
                }
            }
        }

    /** The version is the same whatever is checked of the server. */
    @Test
    fun aClientThatChecksNothingOffersItsCertificateOverTheSameVersions() =
        eachVersion { version, server ->
            if (offeredOver(version)) {
                assertEquals(HandshakeSeen.Full, systemTrust.handshake(server, "localhost", CertificateCheck.Skipped))
                assertEquals(ClientCertificateSeen.Presented, server.nextEnded(), "$version")
            } else {
                assertRefusedUnseen(version, server) { systemTrust.handshake(server, "localhost", CertificateCheck.Skipped) }
            }
        }

    private fun offeredOver(version: TlsVersion): Boolean =
        when (clientCertificateOver) {
            ClientCertificateOver.Tls12AndTls13 -> true
            ClientCertificateOver.Tls13Only -> version == TlsVersion.Tls13
        }

    /**
     * [connect] fails and [server] saw no certificate. It fails for the server's certificate, or for its version where this platform offers no
     * client certificate over [version].
     */
    private suspend fun assertRefusedUnseen(
        version: TlsVersion,
        server: AskingTlsServer,
        connect: suspend () -> HandshakeSeen,
    ) {
        val refused = assertFailsWithFailure<TransportFailure.Tls>("$version") { connect() }
        assertEquals(ClientCertificateSeen.None, server.nextEnded(), "what the server saw over $version")
        if (offeredOver(version)) {
            assertEquals<FailureKind>(FailureKind.notSecure, refused.kind, "$version: $refused")
        } else {
            assertEquals(TlsAlert.ProtocolVersion, assertIs<TlsFault.RefusedByPeer>(refused, "$version").alert, "$version: $refused")
        }
    }

    private suspend fun TestClients.handshake(
        server: AskingTlsServer,
        name: String,
        check: CertificateCheck = CertificateCheck.Required(HostnameCheck.Required),
    ): HandshakeSeen =
        client(anyNameIsLoopback(TlsConfig.Default.withCertificateCheck(check).withClientIdentity(testServerIdentity())))
            .handshakeAs(name, server.port)

    private val systemTrust = TestClients { TcpConnection.allocate(it) }

    private fun eachVersion(block: suspend (TlsVersion, AskingTlsServer) -> Unit) =
        runTestNoTimeSkipping {
            // A simulator with no trust daemon accepts any chain it cannot evaluate (NWHelpers.def), so a refusal means nothing there.
            if (cannotCheckTlsChainHere(ClientCertificateOrderTests::class)) return@runTestNoTimeSkipping
            for (version in listOf(TlsVersion.Tls12, TlsVersion.Tls13)) {
                val server = startAskingTlsServer(version)
                try {
                    block(version, server)
                } finally {
                    server.close()
                }
            }
        }
}
