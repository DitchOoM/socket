package com.ditchoom.tcp

import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.TlsConfig
import com.ditchoom.transport.TlsVersion
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.Untrusted
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * [TlsReconnectTests] against a server that keeps its sessions itself, by id: those Network.framework resumes unasked, so a
 * connection that checks its server must not find one that did not.
 */
class AppleTlsReconnectTests {
    @Test
    fun anUncheckedSessionHeldByTheServerIsNotResumedByAConnectionThatChecks() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            if (cannotCheckTlsChainHere(AppleTlsReconnectTests::class)) return@runTestNoTimeSkipping
            val server = startSessionTlsServer(TlsVersion.Tls12, emptyList(), SessionsHeld.ByTheServer)
            try {
                // Every second connect resumes: an odd number leaves a session to find.
                val seen = List(3) { handshakeWith(server.port, TlsConfig.Insecure).first }
                assertEquals(listOf(HandshakeSeen.Full, HandshakeSeen.Resumed, HandshakeSeen.Full), seen)
                val checked =
                    TransportConfig.Default
                        .leaked()
                        .withConnectTimeout(10.seconds)
                        .withTls(TlsConfig.Default)
                val refused = assertIs<Untrusted>(dialFailure("127.0.0.1", server.port, checked))
                assertIs<TrustFailure.Chain>(refused.why, "$refused")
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
                        NWClientSocketWrapper(anyNameIsLoopback(TlsConfig.Insecure)).handshakeAs(it, server.port)
                    }
                assertEquals(listOf(HandshakeSeen.Full, HandshakeSeen.Full), seen)
            } finally {
                server.close()
            }
        }
}
