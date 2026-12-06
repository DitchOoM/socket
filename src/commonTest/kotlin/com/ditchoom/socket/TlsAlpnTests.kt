package com.ditchoom.socket

import com.ditchoom.data.readString
import com.ditchoom.data.writeString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

/** A TLS client's ALPN offer against a real loopback TLS server ([startAlpnTlsServer]) on every platform. */
class TlsAlpnTests {
    private val h2AndHttp11 = TlsConfig.Insecure.withApplicationProtocols(listOf(ApplicationProtocol.H2, ApplicationProtocol.Http11))

    @Test
    fun serverPicksH2AndTheSocketCarriesBytes() =
        alpnTest(ServerAlpn.Supports(listOf("h2", "http/1.1"))) { port ->
            ClientSocket.connectTls(port, LOOPBACK, h2AndHttp11, config()) { socket ->
                assertEquals(ProtocolNegotiation.Agreed(ApplicationProtocol.H2), socket.handshake.applicationProtocol)
                assertEquals(TlsVersion.Tls13, socket.handshake.version)
                socket.writeString("ping")
                assertEquals("ping", socket.readString(deadline = 5.seconds))
            }
        }

    @Test
    fun serverPicksHttp11() =
        alpnTest(ServerAlpn.Supports(listOf("http/1.1"))) { port ->
            ClientSocket.connectTls(port, LOOPBACK, h2AndHttp11, config()) { socket ->
                assertEquals(ProtocolNegotiation.Agreed(ApplicationProtocol.Http11), socket.handshake.applicationProtocol)
            }
        }

    @Test
    fun serverWithoutAlpnNegotiatesNone() =
        alpnTest(ServerAlpn.Absent) { port ->
            ClientSocket.connectTls(port, LOOPBACK, h2AndHttp11, config()) { socket ->
                assertEquals(ProtocolNegotiation.NotNegotiated, socket.handshake.applicationProtocol)
            }
        }

    @Test
    fun noOfferIsReportedAsNotOffered() =
        alpnTest(ServerAlpn.Supports(listOf("h2"))) { port ->
            ClientSocket.connectTls(port, LOOPBACK, TlsConfig.Insecure, config()) { socket ->
                assertEquals(ProtocolNegotiation.NotOffered, socket.handshake.applicationProtocol)
            }
        }

    @Test
    fun serverRefusingEveryOfferedProtocolFailsTyped() =
        alpnTest(ServerAlpn.Supports(listOf("h3"))) { port ->
            val refused =
                assertFailsWith<NoApplicationProtocolException> {
                    ClientSocket.connectTls(port, LOOPBACK, h2AndHttp11, config()) { }
                }
            assertEquals(listOf(ApplicationProtocol.H2, ApplicationProtocol.Http11), refused.offered)
            assertEquals(ConnectionFailureReason.TlsNoApplicationProtocol, refused.reason)
        }

    @Test
    fun aNonAsciiNameIsOfferedAsItsUtf8Octets() =
        alpnTest(ServerAlpn.Supports(listOf("hé"))) { port ->
            val offer = TlsConfig.Insecure.withApplicationProtocols(listOf(ApplicationProtocol("hé")))
            ClientSocket.connectTls(port, LOOPBACK, offer, config()) { socket ->
                assertEquals(ProtocolNegotiation.Agreed(ApplicationProtocol("hé")), socket.handshake.applicationProtocol)
            }
        }

    private fun config() = TransportConfig(connectTimeout = 10.seconds)

    private fun alpnTest(
        alpn: ServerAlpn,
        block: suspend (port: Int) -> Unit,
    ) = runTestNoTimeSkipping {
        if (isRunningInSimulator()) return@runTestNoTimeSkipping
        val server = startAlpnTlsServer(alpn)
        try {
            block(server.port)
        } finally {
            server.close()
        }
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
    }
}
