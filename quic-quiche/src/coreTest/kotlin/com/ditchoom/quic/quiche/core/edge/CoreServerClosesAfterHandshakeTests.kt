@file:OptIn(com.ditchoom.transport.tls.InsecureTlsApi::class) // a verifier alone decides

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.leakkit.leaked
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicConnectionLife
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicFullHandshakeReason
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicPeerLeaf
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.candidatesDial
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.quic.trust.PeerCertificate
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.ServerCertVerdict
import com.ditchoom.transport.tls.ServerCertVerifier
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * A server whose handler returns the moment it is handed the connection, through the public entry points on every
 * platform: the client's connect returns the connection, already ended or about to be, and what the handshake settled
 * stays readable after the end: how it used a ticket, and the leaf the server presented. The server's chain is checked
 * from the copy the handshake took, so a check still running when the server's close lands reads the whole chain.
 */
class CoreServerClosesAfterHandshakeTests {
    @Test
    fun theConnectReturnsTheConnectionAndItsHandshakeFactsOutliveTheServersClose() =
        recordedBlocking {
            mint().use { served ->
                closingAtOnce(served) { listener ->
                    val pinned = options.withCertificateCheck(CertificateCheck.ShortLivedCertificate.of(served.hash))
                    val client = connected(connect(listener.port.number, pinned))
                    val end = withTimeout(WAIT) { client.awaitQuicEnd() }
                    assertEquals<QuicConnectionEnd>(
                        QuicConnectionEnd.Closed.ByPeer.Protocol(QuicError.NoError),
                        end,
                        "the handler's return closed it gracefully",
                    )
                    assertIs<QuicConnectionLife.Ended>(client.life())
                    assertEquals(QuicResumptionOutcome.FullHandshake(QuicFullHandshakeReason.NoTicketOffered), client.handshake.resumption)
                    assertEquals(ApplicationProtocol("test"), client.handshake.applicationProtocol)
                    assertEquals(served.hash, assertIs<QuicPeerLeaf.Presented>(client.handshake.peerLeaf).sha256)
                }
            }
        }

    @Test
    fun aCheckStillRunningWhenTheServersCloseLandsReadsTheWholeChain() =
        recordedBlocking {
            mint().use { served ->
                closingAtOnce(served) { listener ->
                    var read = ByteArray(0)
                    var chainLength = 0
                    val seen = EndSeen()
                    // The check answers only once the client received the server's CONNECTION_CLOSE and ended.
                    val checking =
                        ServerCertVerifier { chain ->
                            seen.ended.await()
                            read = bytesOf(chain.leaf)
                            chainLength = chain.certificates.size
                            ServerCertVerdict.Trusted
                        }
                    val client =
                        connected(
                            connect(
                                listener.port.number,
                                options.withCertificateCheck(CertificateCheck.VerifiersOnly.of(checking)).withReplay(seen.capture),
                            ),
                        )
                    assertIs<QuicConnectionLife.Ended>(client.life(), "the server's close landed while it was being checked")
                    assertContentEquals(bytesOf(served.der()), read, "the leaf the check read after the close")
                    assertEquals(1, chainLength, "a minted certificate is its own chain")
                    assertEquals(served.hash, assertIs<QuicPeerLeaf.Presented>(client.handshake.peerLeaf).sha256)
                }
            }
        }

    /** Serves [served] with a handler that returns at once, and runs [body] with the listener. */
    private suspend fun closingAtOnce(
        served: PeerCertificate,
        body: suspend (QuicListener<QuicConnection>) -> Unit,
    ) {
        val outcome =
            served.withIdentity { identity ->
                serveQuicOnCore(
                    BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral),
                    QuicTlsConfig.of(identity),
                    options.forServer(),
                    memory = leakedMemory(),
                ) { listener ->
                    coroutineScope {
                        val serving = launch { listener.serve { } }
                        try {
                            body(listener)
                        } finally {
                            serving.cancel()
                        }
                    }
                }
            }
        assertIs<QuicServe.Serving<Unit>>(outcome)
    }

    private suspend fun connect(
        port: Int,
        options: QuicClientOptions,
    ): QuicConnect<QuicConnection> =
        connectQuicOnCore(
            candidatesDial(listOf(SocketAddress(IpAddress(LOOPBACK), Port(port))), "localhost"),
            options,
            TransportConfig.Default.leaked(),
            WAIT,
        )

    private fun connected(connect: QuicConnect<QuicConnection>): QuicConnection =
        assertIs<QuicConnect.Connected<QuicConnection>>(connect, "a server that closed right after its handshake: $connect").value

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        val WAIT = 10.seconds
        val options =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(CertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
    }
}
