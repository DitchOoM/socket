package com.ditchoom.socket.tcp

import com.ditchoom.socket.TlsConfig
import com.ditchoom.socket.TlsVersion
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.TrustFailure
import com.ditchoom.socket.Untrusted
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
            if (isRunningInSimulator()) return@runTestNoTimeSkipping
            val server = startSessionTlsServer(TlsVersion.Tls12, emptyList(), SessionsHeld.ByTheServer)
            try {
                // Every second connect resumes: an odd number leaves a session to find.
                val seen = List(3) { handshakeWith(server.port, TlsConfig.Insecure).first }
                assertEquals(listOf(HandshakeSeen.Full, HandshakeSeen.Resumed, HandshakeSeen.Full), seen)
                val checked = TransportConfig.Default.withConnectTimeout(10.seconds).withTls(TlsConfig.Default)
                val refused = assertIs<Untrusted>(dialFailure("127.0.0.1", server.port, checked))
                assertIs<TrustFailure.Chain>(refused.why, "$refused")
            } finally {
                server.close()
            }
        }
}
