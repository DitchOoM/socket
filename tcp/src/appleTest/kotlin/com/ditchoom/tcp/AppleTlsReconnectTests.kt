package com.ditchoom.tcp

import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.tls.TlsVersion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * [TlsReconnectTests] against a server that keeps its sessions itself, by id: those Network.framework resumes unasked, so a
 * connection that checks its server must not find one that did not.
 */
class AppleTlsReconnectTests {
    @Test
    fun anUncheckedSessionHeldByTheServerIsNotResumedByAConnectionThatChecks() =
        refusedAfterEach { port -> handshakeWith(port, TlsConfig.Insecure).let { } }

    /**
     * The app's own connections, those of its other libraries among them, keep their sessions in the process's place for them. One that
     * takes any certificate leaves a session there that a connection which checks must not find: a resumed certificate is not looked at.
     */
    @Test
    fun aSessionOfTheAppsOwnConnectionIsNotResumedByAConnectionThatChecks() = refusedAfterEach { port -> handshakeOfTheApp(port).let { } }

    /**
     * A connection that checks is refused after every one of [left]. Which of them leave a session to find is Network.framework's to choose
     * (it resumes some and not others), so each is followed by a dial that must not find one.
     */
    private fun refusedAfterEach(left: suspend (Int) -> Unit) =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (cannotCheckTlsChainHere(AppleTlsReconnectTests::class)) return@runTestNoTimeSkipping
            val server = startSessionTlsServer(TlsVersion.Tls12, emptyList(), SessionsHeld.ByTheServer)
            try {
                val checked = TransportConfig.Default.leaked().withConnectTimeout(10.seconds)
                repeat(4) {
                    left(server.port)
                    val refused = assertIs<Untrusted>(dialFailure("127.0.0.1", server.port, checked, tls = TlsConfig.Default))
                    assertIs<TrustFailure.Chain>(refused.why, "$refused")
                }
            } finally {
                server.close()
            }
        }

    /**
     * Network.framework keeps sessions by the address connected to, not the name TLS sends: one made under one name must
     * not be offered under another, whose certificate check it would skip.
     */
    @Test
    fun aSessionIsNotOfferedUnderAnotherNameAtTheSameAddress() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (cannotStartNodeTlsServerHere(AppleTlsReconnectTests::class)) return@runTestNoTimeSkipping
            val server = startSessionTlsServer(TlsVersion.Tls12, emptyList(), SessionsHeld.ByTheServer)
            try {
                val seen =
                    listOf("localhost", "other.test").map {
                        NWTcpConnection(anyNameIsLoopback(TlsConfig.Insecure), NetworkBinding.DefaultRoute).handshakeAs(it, server.port)
                    }
                assertEquals(listOf(HandshakeSeen.Full, HandshakeSeen.Full), seen)
            } finally {
                server.close()
            }
        }

    @Test
    fun aConnectionWithAnchorsOfItsOwnIsNeverResumedByTheServersMemory() = anchorsOfTheirOwn(TlsVersion.Tls12, SessionsHeld.ByTheServer)

    @Test
    fun aConnectionWithAnchorsOfItsOwnIsNeverResumedByTickets() = anchorsOfTheirOwn(TlsVersion.Tls12, SessionsHeld.InTickets)

    /** Network.framework resumes no TLS 1.3 session without early data, so here the refusal is what counts. */
    @Test
    fun aConnectionWithAnchorsOfItsOwnIsNeverResumedOnTls13() = anchorsOfTheirOwn(TlsVersion.Tls13, SessionsHeld.InTickets)

    /**
     * The connections with checks of their own share one place for sessions, which must stay empty: two that trust the server are full
     * handshakes, and one that trusts another root, to the same address right after, is refused, which a resumed session would hide.
     */
    private fun anchorsOfTheirOwn(
        version: TlsVersion,
        held: SessionsHeld,
    ) = runTestNoTimeSkipping(timeout = 60.seconds) {
        if (cannotCheckTlsChainHere(AppleTlsReconnectTests::class)) return@runTestNoTimeSkipping
        val server = startSessionTlsServer(version, emptyList(), held, CompliantTestCertificate.made)
        try {
            val config = anyNameIsLoopback(TlsConfig.Default)
            val trusting = TrustAnchors.Only(listOf(derOf(CompliantTestCertificate.made.certPem)))
            val seen = List(3) { NWTcpConnection(config, NetworkBinding.DefaultRoute, trusting).handshakeAs("localhost", server.port) }
            val unrelated = TrustAnchors.Only(listOf(derOf(UNRELATED_ROOT_PEM)))
            assertFailsWith<TransportException> {
                NWTcpConnection(config, NetworkBinding.DefaultRoute, unrelated).handshakeAs("localhost", server.port)
            }.let {
                assertIs<TransportFailure.Tls.ServerCertificateRejected>(it.failure, "$it")
            }
            assertEquals(List(3) { HandshakeSeen.Full }, seen)
        } finally {
            server.close()
        }
    }

    @Test
    fun aConnectionUnderANameOfItsOwnIsNotResumedByTickets() = aNameOfItsOwn(TlsVersion.Tls12)

    @Test
    fun aConnectionUnderANameOfItsOwnIsNotResumedOnTls13() = aNameOfItsOwn(TlsVersion.Tls13)

    private fun aNameOfItsOwn(version: TlsVersion) =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (cannotStartNodeTlsServerHere(AppleTlsReconnectTests::class)) return@runTestNoTimeSkipping
            val server = startSessionTlsServer(version, emptyList(), SessionsHeld.InTickets)
            try {
                val seen =
                    listOf("localhost", "localhost", "other.test").map {
                        NWTcpConnection(anyNameIsLoopback(TlsConfig.Insecure), NetworkBinding.DefaultRoute).handshakeAs(it, server.port)
                    }
                assertEquals(List(3) { HandshakeSeen.Full }, seen)
            } finally {
                server.close()
            }
        }
}
