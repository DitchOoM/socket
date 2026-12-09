package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.IpFamily
import com.ditchoom.socket.ResolvedAddress
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.quic.IdleTimeout
import com.ditchoom.socket.quic.PeerVerification
import com.ditchoom.socket.quic.QuicConnect
import com.ditchoom.socket.quic.QuicConnection
import com.ditchoom.socket.quic.QuicConnectionEnd
import com.ditchoom.socket.quic.QuicConnectionLife
import com.ditchoom.socket.quic.QuicEndpoint
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuicFullHandshakeReason
import com.ditchoom.socket.quic.QuicListener
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicPeer
import com.ditchoom.socket.quic.QuicPeerLeaf
import com.ditchoom.socket.quic.QuicResumptionOutcome
import com.ditchoom.socket.quic.QuicServe
import com.ditchoom.socket.quic.connectQuicOnCore
import com.ditchoom.socket.quic.serveQuicOnCore
import com.ditchoom.socket.quic.trust.PeerCertificate
import com.ditchoom.socket.quic.trust.ServerCertVerdict
import com.ditchoom.socket.quic.trust.ServerCertVerifier
import com.ditchoom.socket.testkit.flight.recordedBlocking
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
                    val pinned = options.copy(serverCertificateHashes = listOf(served.hash))
                    val client = connected(connect(listener.port, pinned))
                    val end = withTimeout(WAIT) { client.awaitEnd() }
                    assertEquals<QuicConnectionEnd>(
                        QuicConnectionEnd.ByASide.ByPeerTransport(QuicError.NoError),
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
                        connected(connect(listener.port, options.copy(serverCertVerifiers = listOf(checking), trace = seen.tracing)))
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
        body: suspend (QuicListener) -> Unit,
    ) {
        val outcome =
            served.withPemFiles { tls ->
                serveQuicOnCore(0, LOOPBACK, tls, options) { listener ->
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
        options: QuicOptions,
    ): QuicConnect<QuicConnection> =
        connectQuicOnCore(
            QuicPeer.Candidates(listOf(QuicEndpoint(ResolvedAddress(LOOPBACK, IpFamily.V4), port)), "localhost"),
            options,
            TransportConfig.Default,
            WAIT,
        )

    private fun connected(connect: QuicConnect<QuicConnection>): QuicConnection =
        assertIs<QuicConnect.Connected<QuicConnection>>(connect, "a server that closed right after its handshake: $connect").value

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        val WAIT = 10.seconds
        val options =
            QuicOptions(
                applicationProtocols = listOf(ApplicationProtocol("test")),
                peerVerification = PeerVerification.Skipped,
                idleTimeout = IdleTimeout.After(10.seconds),
            )
    }
}
