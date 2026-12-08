package com.ditchoom.socket

import com.ditchoom.data.readString
import com.ditchoom.data.writeString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

/**
 * Reconnecting to a TLS server resumes the session, and only to the same port under the same trust: resuming skips the
 * certificate. The evidence is the server's own ([startSessionTlsServer]).
 */
class TlsReconnectTests {
    private val resumed = if (reconnectsOver(TlsVersion.Tls13) == Reconnects.NotResumed) TlsVersion.Tls12 else TlsVersion.Tls13

    @Test
    fun reconnectingResumesOnTls13() = reconnectingResumes(TlsVersion.Tls13)

    @Test
    fun reconnectingResumesOnTls12() = reconnectingResumes(TlsVersion.Tls12)

    private fun reconnectingResumes(version: TlsVersion) =
        sessionTest(version) { server ->
            val seen = List(3) { handshakeWith(server.port, TlsConfig.Insecure).first }
            when (reconnectsOver(version)) {
                Reconnects.Resumed -> assertEquals(listOf(HandshakeSeen.Full, HandshakeSeen.Resumed, HandshakeSeen.Resumed), seen)
                Reconnects.ResumedEverySecondTime -> assertEquals(listOf(HandshakeSeen.Full, HandshakeSeen.Resumed, HandshakeSeen.Full), seen)
                // Connecting is all that is asked: an OS release that starts to resume is no failure.
                Reconnects.NotResumed -> Unit
            }
        }

    /** The protocols offered are no part of a session (RFC 8446 section 4.2.10 ties them to 0-RTT only). */
    @Test
    fun aResumedConnectionNegotiatesItsOwnProtocol() =
        sessionTest(resumed, listOf("h2", "http/1.1")) { server ->
            val seen =
                listOf(ApplicationProtocol.H2, ApplicationProtocol.Http11).map {
                    handshakeWith(server.port, TlsConfig.Insecure.withApplicationProtocols(listOf(it)))
                }
            assertEquals(
                listOf(
                    HandshakeSeen.Full to ProtocolNegotiation.Agreed(ApplicationProtocol.H2),
                    HandshakeSeen.Resumed to ProtocolNegotiation.Agreed(ApplicationProtocol.Http11),
                ),
                seen,
            )
        }

    @Test
    fun aSessionIsNotOfferedToAnotherPortOnTls13() = aSessionIsNotOfferedToAnotherPort(TlsVersion.Tls13)

    @Test
    fun aSessionIsNotOfferedToAnotherPortOnTls12() = aSessionIsNotOfferedToAnotherPort(TlsVersion.Tls12)

    private fun aSessionIsNotOfferedToAnotherPort(version: TlsVersion) =
        sessionTest(version) { server ->
            handshakeWith(server.port, TlsConfig.Insecure)
            assertEquals(HandshakeSeen.Full, handshakeWith(server.otherPort, TlsConfig.Insecure).first)
        }

    @Test
    fun anUncheckedSessionIsNotResumedByAConnectionThatChecksOnTls13() = anUncheckedSessionIsNotResumed(TlsVersion.Tls13)

    @Test
    fun anUncheckedSessionIsNotResumedByAConnectionThatChecksOnTls12() = anUncheckedSessionIsNotResumed(TlsVersion.Tls12)

    private fun anUncheckedSessionIsNotResumed(version: TlsVersion) =
        sessionTest(version) { server ->
            handshakeWith(server.port, TlsConfig.Insecure)
            assertFailsWith<SSLSocketException> { handshakeWith(server.port, TlsConfig.Default) }
        }

    private fun sessionTest(
        version: TlsVersion,
        alpn: List<String> = emptyList(),
        block: suspend (SessionTlsServer) -> Unit,
    ) = runTestNoTimeSkipping(timeout = 60.seconds) {
        if (isRunningInSimulator()) return@runTestNoTimeSkipping
        val server = startSessionTlsServer(version, alpn)
        try {
            block(server)
        } finally {
            server.close()
        }
    }
}

/** Connects, says hi, and answers what the server saw (its tickets come before its first byte) and the protocol agreed on. */
internal suspend fun handshakeWith(
    port: Int,
    tls: TlsConfig,
): Pair<HandshakeSeen, ProtocolNegotiation> =
    ClientSocket.connectTls(port, "127.0.0.1", tls, TransportConfig(connectTimeout = 10.seconds)) { socket ->
        socket.writeString("hi")
        HandshakeSeen.valueOf(socket.readString(deadline = 10.seconds)) to socket.handshake.applicationProtocol
    }
