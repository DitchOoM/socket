package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.NoCommonProtocol
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.ProtocolNegotiation
import com.ditchoom.transport.tls.TlsVersion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/** A TLS client's ALPN offer against a real loopback TLS server ([startAlpnTlsServer]) on every platform. */
class TlsAlpnTests {
    private val h2AndHttp11 =
        TlsConfig.Insecure.withApplicationProtocols(
            listOf(ApplicationProtocol("h2"), ApplicationProtocol("http/1.1")),
        )

    @Test
    fun serverPicksH2AndTheSocketCarriesBytes() =
        alpnTest(ServerAlpn.Supports(listOf("h2", "http/1.1"))) { port ->
            connectTcp(Dial(LOOPBACK, port), h2AndHttp11, config = config()) {
                val socket = this
                assertEquals(ProtocolNegotiation.Agreed(ApplicationProtocol("h2")), socket.negotiated.alpn)
                assertEquals(TlsVersion.Tls13, socket.negotiated.version)
                socket.write { writeText("ping") }.orThrow()
                assertEquals("ping", socket.readString(deadline = 5.seconds))
            }.orReturn { error("no connection: $it") }
        }

    @Test
    fun serverPicksHttp11() =
        alpnTest(ServerAlpn.Supports(listOf("http/1.1"))) { port ->
            connectTcp(Dial(LOOPBACK, port), h2AndHttp11, config = config()) {
                val socket = this
                assertEquals(ProtocolNegotiation.Agreed(ApplicationProtocol("http/1.1")), socket.negotiated.alpn)
            }.orReturn { error("no connection: $it") }
        }

    @Test
    fun serverWithoutAlpnNegotiatesNone() =
        alpnTest(ServerAlpn.Absent) { port ->
            connectTcp(Dial(LOOPBACK, port), h2AndHttp11, config = config()) {
                val socket = this
                assertEquals(ProtocolNegotiation.NotNegotiated, socket.negotiated.alpn)
            }.orReturn { error("no connection: $it") }
        }

    @Test
    fun noOfferIsReportedAsNotOffered() =
        alpnTest(ServerAlpn.Supports(listOf("h2"))) { port ->
            connectTcp(Dial(LOOPBACK, port), TlsConfig.Insecure, config = config()) {
                val socket = this
                assertEquals(ProtocolNegotiation.NotOffered, socket.negotiated.alpn)
            }.orReturn { error("no connection: $it") }
        }

    @Test
    fun serverRefusingEveryOfferedProtocolFailsTyped() =
        alpnTest(ServerAlpn.Supports(listOf("h3"))) { port ->
            // ART's Conscrypt server completes the handshake with no protocol, not the no_application_protocol alert (RFC 7301 3.2).
            if (skippedOnArt(TlsAlpnTests::class, ART_NO_ALPN_REFUSAL)) return@alpnTest
            val refused =
                connectTcp(Dial(LOOPBACK, port), h2AndHttp11, config = config()) { fail("connected with no protocol agreed") }
                    .fold({ fail("connected with no protocol agreed") }, { it })
            assertIs<NoCommonProtocol>(refused)
            assertEquals(listOf(ApplicationProtocol("h2"), ApplicationProtocol("http/1.1")), refused.offered)
        }

    @Test
    fun aNonAsciiNameIsOfferedAsItsUtf8Octets() =
        alpnTest(ServerAlpn.Supports(listOf("hé"))) { port ->
            // Android's SSLParameters.setApplicationProtocols throws on a name outside ASCII.
            if (skippedOnArt(TlsAlpnTests::class, ART_ASCII_ALPN_ONLY)) return@alpnTest
            val offer = TlsConfig.Insecure.withApplicationProtocols(listOf(ApplicationProtocol("hé")))
            val expected = ProtocolNegotiation.Agreed(ApplicationProtocol("hé"))
            // The evidence a red needs: what the client's TLS API returned, what was offered, what the server selected.
            var evidence = ""
            connectTcp(Dial(LOOPBACK, port), offer, config = config()) {
                val socket = this
                val seen = socket.negotiated.alpn
                if (seen != expected) evidence = "client saw $seen; its TLS API returned ${clientSaw(socket)}"
            }.orReturn { error("no connection: $it") }
            if (evidence.isNotEmpty()) {
                val offered = "hé".encodeToByteArray().joinToString(" ") { (it.toInt() and 0xff).toString(16) }
                fail("expected $expected: $evidence; offered octets $offered; the server says: ${served()}")
            }
        }

    private fun config() = TransportConfig.Default.leaked().withConnectTimeout(10.seconds)

    private fun alpnTest(
        alpn: ServerAlpn,
        block: suspend AlpnTlsServer.(port: Int) -> Unit,
    ) = runTestNoTimeSkipping {
        if (cannotStartNodeTlsServerHere(TlsAlpnTests::class)) return@runTestNoTimeSkipping
        val server = startAlpnTlsServer(alpn)
        try {
            server.block(server.port)
        } finally {
            server.close()
        }
    }

    private companion object {
        const val ART_NO_ALPN_REFUSAL = "ART's Conscrypt server does not refuse a client whose protocols it lacks"
        const val ART_ASCII_ALPN_ONLY = "ART's SSLParameters.setApplicationProtocols accepts ASCII names only"
        const val LOOPBACK = "127.0.0.1"
    }
}
