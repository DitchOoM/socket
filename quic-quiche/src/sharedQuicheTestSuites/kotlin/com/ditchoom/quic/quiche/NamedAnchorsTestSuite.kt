package com.ditchoom.quic.quiche

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.LinkClass
import com.ditchoom.quic.QUIC_ISSUED_CONN_ID_LEN
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.core.conn.HandshakeBound
import com.ditchoom.quic.quiche.core.conn.HandshakeRule
import com.ditchoom.quic.quiche.core.conn.PtoRule
import com.ditchoom.quic.quiche.core.edge.buildClientConfig
import com.ditchoom.quic.quiche.core.edge.configureServer
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testshared.pathOf
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.TrustedRoots
import com.ditchoom.udp.encodeToNative
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The authorities an endpoint's options name are all it trusts, while a file this process's `SSL_CERT_FILE` names vouches for
 * another: for a client's server and for a server's client, over a pair of real configs built as a connect and a serve build them.
 */
abstract class NamedAnchorsTestSuite {
    internal abstract val env: MigrationSimEnv

    /** The path of a file that holds [text]. */
    protected abstract fun fileWith(
        name: String,
        text: String,
    ): String

    /** Runs [block] while `SSL_CERT_FILE` names a file with [TrustTestMaterial.OTHER_CERT] in it. */
    protected abstract fun whileTheDefaultFileVouchesForTheOther(block: () -> Unit)

    /** A certificate and its key, as files. */
    protected class Identity(
        val chain: String,
        val key: String,
    )

    protected val named by lazy {
        Identity(fileWith("named.crt", TrustTestMaterial.NAMED_CERT), fileWith("named.key", TrustTestMaterial.NAMED_KEY))
    }
    protected val other by lazy {
        Identity(fileWith("other.crt", TrustTestMaterial.OTHER_CERT), fileWith("other.key", TrustTestMaterial.OTHER_KEY))
    }

    protected val options: QuicClientOptions = migrationSimOptions().withCertificateCheck(CertificateCheck.Required.Default)
    protected val namingOne: QuicClientOptions =
        options.withCertificateCheck(
            CertificateCheck.Required.Default.withRoots(
                TrustedRoots.only(TrustTestMaterial.NAMED_CERT.toReadBuffer()).getOrElse { fail("$it") },
            ),
        )

    /** A server that asks its clients for a certificate of the authority the client above names. */
    private val asks: ClientAuth =
        ClientAuth.Optional(
            TrustedRoots.only(TrustTestMaterial.NAMED_CERT.toReadBuffer()).getOrElse { fail("$it") },
        )

    /** What an endpoint's completed handshake says of its peer's certificate, or the alert it ended the handshake with. */
    protected sealed interface Seen {
        data object PeerWithCertificate : Seen

        data object PeerWithout : Seen

        data class Refused(
            val alert: Int,
        ) : Seen

        data object NotEstablished : Seen
    }

    @Test
    fun aClientRefusesAServerOfAnAuthorityItDoesNotName() =
        whileTheDefaultFileVouchesForTheOther {
            assertEquals(Seen.Refused(UNKNOWN_CA), handshake(client = namingOne, serverIs = other).client)
        }

    @Test
    fun aClientAcceptsAServerOfTheAuthorityItNames() =
        whileTheDefaultFileVouchesForTheOther {
            assertEquals(Seen.PeerWithCertificate, handshake(client = namingOne, serverIs = named).client)
        }

    @Test
    fun aServerAcceptsAClientOfTheAuthorityItNames() =
        whileTheDefaultFileVouchesForTheOther {
            assertEquals(Seen.PeerWithCertificate, handshake(namingOne, named, asks, listOf(named)).server)
        }

    @Test
    fun aServerRefusesAClientOfAnAuthorityItDoesNotName() =
        whileTheDefaultFileVouchesForTheOther {
            assertEquals(Seen.Refused(UNKNOWN_CA), handshake(namingOne, named, asks, listOf(other)).server)
        }

    /** Naming authorities asks for a certificate and requires none. */
    @Test
    fun aServerThatNamesAnAuthorityServesAClientWithoutACertificate() =
        whileTheDefaultFileVouchesForTheOther {
            assertEquals(Seen.PeerWithout, handshake(namingOne, named, asks).server)
        }

    /** With nothing to check one against a server asks for no certificate, so a client that has one is served as one without. */
    @Test
    fun aServerThatNamesNoAuthorityReportsNoClientCertificate() =
        whileTheDefaultFileVouchesForTheOther {
            for (client in listOf(named, other)) {
                assertEquals(Seen.PeerWithout, handshake(namingOne, named, ClientAuth.None, listOf(client)).server)
            }
        }

    /** Read quiche's ticket directly. The public client suppresses tickets when it presents an identity. */
    @Test
    fun aRequiredListenerIssuesNoTicketEvenToATrustedClient() =
        whileTheDefaultFileVouchesForTheOther {
            val required = ClientAuth.Required(TrustedRoots.only(TrustTestMaterial.NAMED_CERT.toReadBuffer()).getOrElse { fail("$it") })
            val optionalPair = handshake(namingOne, named, asks, listOf(named))
            val requiredPair = handshake(namingOne, named, required, listOf(named))
            assertEquals(Seen.PeerWithCertificate, optionalPair.server)
            assertEquals(Seen.PeerWithCertificate, requiredPair.server)
            assertTrue(optionalPair.ticketIssued)
            assertFalse(requiredPair.ticketIssued)
        }

    protected class Pair(
        val client: Seen,
        val server: Seen,
        val ticketIssued: Boolean,
    )

    /** Carries a handshake to its end between a client with the certificate [clientIs] holds, if any, and a server that is [serverIs]. */
    protected fun handshake(
        client: QuicClientOptions,
        serverIs: Identity,
        clientAuth: ClientAuth = ClientAuth.None,
        clientIs: List<Identity> = emptyList(),
    ): Pair {
        val api = env.api
        val memory = leakedMemory()

        fun <T> cString(
            text: String,
            use: (Long) -> T,
        ): T {
            val name = simNullTerminated(text, memory)
            return use(name.nativeMemoryAccess!!.nativeAddress.toLong()).also { name.freeNativeMemory() }
        }

        val clientConfig = buildClientConfig(api, client, RULE, memory)
        for (identity in clientIs) {
            check(cString(identity.chain) { api.configLoadCertChainFromPemFile(clientConfig, it) } == 0)
            check(cString(identity.key) { api.configLoadPrivKeyFromPemFile(clientConfig, it) } == 0)
        }
        val serverConfig = api.configNew(QUIC_V1)
        configureServer(
            api,
            serverConfig,
            QuicTlsConfig.of(pemIdentity(pathOf(serverIs.chain), pathOf(serverIs.key))).withClientAuth(clientAuth),
            options.forServer(),
            memory,
            RULE,
        )

        val clientAt = env.codec.encodeToNative(CLIENT_AT, memory)
        val serverAt = env.codec.encodeToNative(SERVER_AT, memory)
        val clientId = testScid(memory, Random(1))
        val serverId = testScid(memory, Random(2))
        val clientConn =
            cString(NAME) { name ->
                api.connect(
                    name,
                    NAME.length,
                    clientId.nativeMemoryAccess!!.nativeAddress.toLong(),
                    QUIC_ISSUED_CONN_ID_LEN,
                    clientAt.address,
                    clientAt.length,
                    serverAt.address,
                    serverAt.length,
                    clientConfig,
                )
            }
        val accepted =
            api.accept(
                serverId.nativeMemoryAccess!!.nativeAddress.toLong(),
                QUIC_ISSUED_CONN_ID_LEN,
                0L,
                0,
                serverAt.address,
                serverAt.length,
                clientAt.address,
                clientAt.length,
                serverConfig,
            )
        val serverConn = (accepted as QuicheAccept.Made).conn
        val toClient = api.recvInfoNew(serverAt.address, serverAt.length, clientAt.address, clientAt.length)
        val toServer = api.recvInfoNew(clientAt.address, clientAt.length, serverAt.address, serverAt.length)
        val sendInfo = api.sendInfoNew()
        val datagram = memory.allocate(MAX_DATAGRAM.bytes)
        val bytes = datagram.nativeMemoryAccess!!.nativeAddress.toLong()

        fun carry(
            from: QuicheConn,
            to: QuicheConn,
            info: QuicheRecvInfo,
        ): Boolean {
            var any = false
            while (true) {
                val n = api.connSend(from, bytes, MAX_DATAGRAM, sendInfo)
                if (n <= 0) return any
                any = true
                api.connRecv(to, bytes, n, info)
            }
        }

        fun seen(conn: QuicheConn): Seen {
            val error = api.connLocalError(conn)
            return when {
                error is QuicError.CryptoError -> Seen.Refused(error.tlsAlert)
                !api.connIsEstablished(conn) -> Seen.NotEstablished
                api.connPeerCert(conn, bytes, MAX_DATAGRAM) > 0 -> Seen.PeerWithCertificate
                else -> Seen.PeerWithout
            }
        }

        while (carry(clientConn, serverConn, toServer) or carry(serverConn, clientConn, toClient)) Unit
        val pair = Pair(seen(clientConn), seen(serverConn), api.connSession(clientConn, 0L, 0) > 0)
        api.sendInfoFree(sendInfo)
        api.recvInfoFree(toClient)
        api.recvInfoFree(toServer)
        api.connFree(clientConn)
        api.connFree(serverConn)
        api.configFree(clientConfig)
        api.configFree(serverConfig)
        clientAt.free()
        serverAt.free()
        for (buffer in listOf(clientId, serverId, datagram)) buffer.freeNativeMemory()
        return pair
    }

    protected companion object {
        /** TLS `unknown_ca` (RFC 8446 section 6.2). */
        const val UNKNOWN_CA = 48
        private const val QUIC_V1 = 1
        private const val MAX_DATAGRAM = 1500
        private const val NAME = "localhost"
        private val RULE = HandshakeRule(PtoRule.Rfc9002, HandshakeBound.UntilClosed, LinkClass.Unknown)
        private val CLIENT_AT = SocketAddress(IpAddress("127.0.0.1"), Port(40001))
        private val SERVER_AT = SocketAddress(IpAddress("127.0.0.1"), Port(40002))
    }
}
