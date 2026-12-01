package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.socket.CertificateHashPinningFailure
import com.ditchoom.socket.IpFamily
import com.ditchoom.socket.ResolvedAddress
import com.ditchoom.socket.ServerCertificateRejection
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.quic.CertificateHash
import com.ditchoom.socket.quic.QuicConnect
import com.ditchoom.socket.quic.QuicConnectionEnd
import com.ditchoom.socket.quic.QuicEndpoint
import com.ditchoom.socket.quic.QuicListener
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicPeer
import com.ditchoom.socket.quic.QuicServe
import com.ditchoom.socket.quic.ServerCertVerdict
import com.ditchoom.socket.quic.ServerCertVerifier
import com.ditchoom.socket.quic.ServerCertificateRefusal
import com.ditchoom.socket.quic.connectQuicOnCore
import com.ditchoom.socket.quic.core.testing.coreTest
import com.ditchoom.socket.quic.core.testing.platformTlsConfig
import com.ditchoom.socket.quic.serveQuicOnCore
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * A server the client's check refused is answered with why: [QuicConnectionEnd.ServerCertificateRefused] carrying the
 * pin's or the verifier's own reason, never a bare TLS alert.
 */
class CoreServerCertificateRefusalTests {
    @Test
    fun aWrongPinIsAnsweredAsTheHashMismatchItWas() =
        coreTest("CoreServerCertificateRefusalTests.aWrongPinIsAnsweredAsTheHashMismatchItWas") {
            val refusal = refusalOf(coreTestOptions.copy(serverCertificateHashes = listOf(zeroHash())))
            val pin = assertIs<ServerCertificateRefusal.Pin>(refusal)
            assertIs<CertificateHashPinningFailure.HashMismatch>(pin.failure, "the pin's own reason: ${pin.failure}")
            Unit
        }

    @Test
    fun aVerifiersRejectionIsAnsweredWithTheVerifiersReason() =
        coreTest("CoreServerCertificateRefusalTests.aVerifiersRejectionIsAnsweredWithTheVerifiersReason") {
            val rejecting =
                coreTestOptions.copy(
                    serverCertVerifiers = listOf(ServerCertVerifier { ServerCertVerdict.Rejected("not our key") }),
                )
            val chain = assertIs<ServerCertificateRefusal.Chain>(refusalOf(rejecting))
            assertEquals<ServerCertificateRejection>(ServerCertificateRejection.RejectedByVerifier("not our key"), chain.rejection)
        }

    /** Connects to a core server with [options] and answers the refusal the connect failed with. */
    private suspend fun kotlinx.coroutines.CoroutineScope.refusalOf(options: QuicOptions): ServerCertificateRefusal {
        val listener = assertIs<QuicServe.Serving<QuicListener>>(serveQuicOnCore(0, LOOPBACK, platformTlsConfig(), coreTestOptions)).value
        val serving = launch { listener.handleConnections { it.awaitEnd() } }
        try {
            val peer = QuicPeer.Candidates(listOf(QuicEndpoint(ResolvedAddress(LOOPBACK, IpFamily.V4), listener.port)), "localhost")
            val connect = connectQuicOnCore(peer, options, TransportConfig(), WAIT) { }
            val failed = assertIs<QuicConnect.Failed>(connect, "a refused server does not connect")
            return assertIs<QuicConnectionEnd.ServerCertificateRefused>(failed.end, "a refused server is answered with why").refusal
        } finally {
            serving.cancel()
            listener.close()
        }
    }

    private fun zeroHash(): CertificateHash =
        CertificateHash(
            BufferFactory.deterministic().allocate(32).apply {
                repeat(32) { writeByte(0) }
                resetForRead()
            },
        )

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        val WAIT = 10.seconds
    }
}
