package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.leakkit.leaked
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.candidatesDial
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.ClientTrust
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** Anchors in a block that is no certificate are refused by name, and not told as a crash (JVM) or as a server that cannot be trusted (native). */
class CoreDamagedAnchorsTests {
    private val damaged = ClientTrust.Anchors("-----BEGIN CERTIFICATE-----\nAA==\n-----END CERTIFICATE-----\n".toReadBuffer())

    @Test
    fun aClientsAreRefused() =
        recordedBlocking {
            // Nobody listens: what is refused never comes as far as a packet.
            val peer = candidatesDial(listOf(SocketAddress(IpAddress(LOOPBACK), Port(9))), "localhost")
            val connect =
                connectQuicOnCore(
                    peer,
                    coreTestOptions.withCertificateCheck(QuicCertificateCheck.Required.Default.withRoots(damaged)),
                    TransportConfig.Default.leaked(),
                    10.seconds,
                ) {
                }
            assertEquals<QuicRefusal>(QuicRefusal.Option.Trust.NoCertificate, assertIs<QuicConnect.Refused>(connect).refusal)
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
            assertEquals<QuicRefusal>(QuicRefusal.Option.Trust.NoCertificate, assertIs<QuicServe.Refused>(serve).refusal)
        }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
    }
}
