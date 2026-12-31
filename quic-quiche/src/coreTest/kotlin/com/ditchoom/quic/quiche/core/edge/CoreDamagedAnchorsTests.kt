package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.leakkit.leaked
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.TrustTestMaterial
import com.ditchoom.quic.quiche.candidatesDial
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.TrustedRoots
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/** Roots that BoringSSL cannot read, though they were read when they were made, are refused by name, and not told as a crash (JVM) or as a server that cannot be trusted (native). */
class CoreDamagedAnchorsTests {
    /** An authority but for its signature, whose BIT STRING says that nine bits of its last byte are unused. */
    private val damaged = TrustedRoots.only(withABrokenSignature(TrustTestMaterial.NAMED_CERT).toReadBuffer()).getOrElse { fail("$it") }

    @Test
    fun aClientsAreRefused() =
        recordedBlocking {
            // Nobody listens: what is refused never comes as far as a packet.
            val peer = candidatesDial(listOf(SocketAddress(IpAddress(LOOPBACK), Port(9))), "localhost")
            val connect =
                connectQuicOnCore(
                    peer,
                    coreTestOptions.withCertificateCheck(CertificateCheck.Required.Default.withRoots(damaged)),
                    TransportConfig.Default.leaked(),
                    10.seconds,
                ) {
                }
            assertEquals<QuicRefusal>(QuicRefusal.Option.Trust.RootsNotRead, assertIs<QuicConnect.Refused>(connect).refusal)
        }

    @Test
    fun aServersForItsClientsAreRefused() =
        recordedBlocking {
            val serve =
                serveQuicOnCore(
                    BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral),
                    platformTlsConfig().withClientAuth(ClientAuth.Optional(damaged)),
                    coreTestOptions.forServer(),
                    memory = leakedMemory(),
                )
            assertEquals<QuicRefusal>(QuicRefusal.Option.Trust.RootsNotRead, assertIs<QuicServe.Refused>(serve).refusal)
        }

    @OptIn(ExperimentalEncodingApi::class)
    private fun withABrokenSignature(pem: String): String {
        val der = Base64.decode(pem.lines().filterNot { it.startsWith("-----") }.joinToString("") { it.trim() })
        // The signature is the last element: 03, its length, the count of unused bits, and an ECDSA signature or an RSA one.
        val at = der.indices.last { der[it] == BIT_STRING && der.size - it - 2 == der[it + 1].toInt() && der[it + 2] == 0.toByte() }
        der[at + 2] = 9
        return "-----BEGIN CERTIFICATE-----\n${Base64.encode(der).chunked(64).joinToString("\n")}\n-----END CERTIFICATE-----\n"
    }

    private companion object {
        const val BIT_STRING: Byte = 3
        const val LOOPBACK = "127.0.0.1"
    }
}
