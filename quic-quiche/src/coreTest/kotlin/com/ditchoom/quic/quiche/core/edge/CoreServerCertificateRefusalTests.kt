@file:OptIn(com.ditchoom.transport.tls.InsecureTlsApi::class) // a verifier alone decides

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.leakkit.leaked
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.candidatesDial
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.CertificateHashPinningFailure
import com.ditchoom.transport.PeerCertificateRejection
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.transport.tls.ServerCertVerdict
import com.ditchoom.transport.tls.ServerCertVerifier
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * A server the client's check refused is answered with why: [QuicConnectionEnd.Refused.Certificate.Theirs] carrying the
 * pin's or the verifier's own reason, never a bare TLS alert.
 */
class CoreServerCertificateRefusalTests {
    @Test
    fun aWrongPinIsAnsweredAsTheHashMismatchItWas() =
        recordedBlocking {
            val refusal = refusalOf(coreTestOptions.withCertificateCheck(CertificateCheck.ShortLivedCertificate.of(zeroHash())))
            val pin = assertIs<TrustFailure.Hash>(refusal)
            assertIs<CertificateHashPinningFailure.HashMismatch>(pin.failure, "the pin's own reason: ${pin.failure}")
            Unit
        }

    @Test
    fun aVerifiersRejectionIsAnsweredWithTheVerifiersReason() =
        recordedBlocking {
            val rejecting =
                coreTestOptions.withCertificateCheck(
                    CertificateCheck.VerifiersOnly.of(
                        ServerCertVerifier {
                            ServerCertVerdict.Rejected("not our key")
                        },
                    ),
                )
            val chain = assertIs<TrustFailure.Chain>(refusalOf(rejecting))
            assertEquals<PeerCertificateRejection>(PeerCertificateRejection.RejectedByVerifier("not our key"), chain.rejection)
        }

    /** Connects to a core server with [options] and answers the refusal the connect failed with. */
    private suspend fun kotlinx.coroutines.CoroutineScope.refusalOf(options: QuicClientOptions): TrustFailure {
        val listener =
            assertIs<QuicServe.Serving<QuicListener<QuicConnection>>>(
                serveQuicOnCore(
                    BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral),
                    platformTlsConfig(),
                    coreTestOptions.forServer(),
                    memory = leakedMemory(),
                ),
            ).value
        val serving = launch { listener.serve { awaitEnd() } }
        try {
            val peer = candidatesDial(listOf(SocketAddress(IpAddress(LOOPBACK), Port(listener.port.number))), "localhost")
            val connect = connectQuicOnCore(peer, options, TransportConfig.Default.leaked(), WAIT) { }
            val failed = assertIs<QuicConnect.Failed>(connect, "a refused server does not connect")
            return assertIs<QuicConnectionEnd.Refused.Certificate.Theirs>(failed.end, "a refused server is answered with why").refusal
        } finally {
            serving.cancel()
            listener.closeAll()
        }
    }

    private fun zeroHash(): CertificateHash =
        CertificateHash
            .sha256(
                BufferFactory.deterministic().allocate(32.bytes).apply {
                    repeat(32) { writeByte(0) }
                    resetForRead()
                },
            ).fold({ it }, { error("$it") })

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        val WAIT = 10.seconds
    }
}
