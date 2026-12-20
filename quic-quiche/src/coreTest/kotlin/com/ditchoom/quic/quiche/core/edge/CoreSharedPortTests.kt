@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.writeBytes
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicIncomingStream
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicReceiveStream
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.outcome.getOrElse as outcomeGetOrElse
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.quic.readEach
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.udp.AnyPeerDatagramChannel
import com.ditchoom.udp.Unclaimed
import com.ditchoom.udp.UdpSocket
import com.ditchoom.udp.share
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.testkit.udp.Rfc9443Claims
import com.ditchoom.quic.quiche.link.QuicClaim
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * QUIC on a port the caller shares with ICE and STUN (RFC 9443), the shape of direct peer-to-peer QUIC over ICE: the
 * controlled side serves on the QUIC branch of its demultiplexed socket and the controlling side dials from the QUIC
 * branch of its own. Each branch carries QUIC while the other branch of the same socket carries STUN, and closing the
 * connection and the listener leaves both sockets serving STUN.
 */
class CoreSharedPortTests {
    @Test
    fun aClientAndAServerEachOnASharedPortEchoWhileStunRidesTheSamePorts() =
        recordedBlocking {
            sharedPorts { server, client ->
                val listener = serving(server)
                val handlers = launch { listener.serve { handleStreams(::sharedPortEcho) } }
                val connection = dial(client, server)
                // STUN crosses both ports in both directions while the QUIC connection on them is open.
                assertStunCrosses(client, server)
                assertSharedPortEchoes(connection, 0)
                assertStunCrosses(server, client)
                assertSharedPortEchoes(connection, 1)
                connection.close(Shutdown.Immediate)
                handlers.cancel()
                listener.closeAll()
            }
        }

    @Test
    fun closingTheConnectionAndTheListenerLeavesBothSharedPortsServing() =
        recordedBlocking {
            sharedPorts { server, client ->
                val listener = serving(server)
                val handlers = launch { listener.serve { handleStreams(::sharedPortEcho) } }
                val connection = dial(client, server)
                assertSharedPortEchoes(connection, 0)
                connection.close(Shutdown.Immediate)
                handlers.cancel()
                // The listener's close returns once its loop stopped and let go of its socket.
                listener.closeAll()
                assertTrue(server.socket.quic.isOpen, "the server's QUIC branch is the caller's, and stays open")
                assertStunCrosses(client, server)
                assertStunCrosses(server, client)
                // A second connection on the same branches once the first ones let go of them: one QUIC role per channel.
                assertTrue(eventually(LENT_WAIT) { claimable(server.socket.quic) && claimable(client.socket.quic) }, "both let go")
                val second = serving(server)
                val again = launch { second.serve { handleStreams(::sharedPortEcho) } }
                val reconnected = dial(client, server)
                assertSharedPortEchoes(reconnected, 2)
                assertTrue(client.socket.quic.isOpen, "the client's QUIC branch is the caller's, and stays open")
                reconnected.close(Shutdown.Immediate)
                again.cancel()
                second.closeAll()
                assertStunCrosses(client, server)
            }
        }

    /** One shared socket: QUIC's handle, STUN's handle, and the STUN datagrams (as copied lengths) the STUN handle received. */
    private class SharedPorts(
        val socket: SharedQuic,
        val stunHandle: AnyPeerDatagramChannel,
        val stun: Channel<Int>,
    )

    /** Two shared loopback sockets, closed once [body] returns. */
    private suspend fun CoroutineScope.sharedPorts(body: suspend (server: SharedPorts, client: SharedPorts) -> Unit) {
        val server = sharedPort()
        val client = sharedPort()
        try {
            body(server, client)
        } finally {
            server.socket.close()
            client.socket.close()
        }
    }

    private suspend fun CoroutineScope.sharedPort(): SharedPorts {
        val channel = UdpSocket.bind(BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral), bufferFactory = leakedMemory())
        val shared =
            channel
                .share(this, bufferFactory = leakedMemory()) {
                    val quic = claim(QuicClaim)
                    val stun = claim(Rfc9443Claims.Stun)
                    unclaimed(Unclaimed.Drop)
                    quic to stun
                }.outcomeGetOrElse { throw AssertionError("the shared port was refused: $it") }
        val stun = Channel<Int>(Channel.UNLIMITED)
        launch { shared.handles.second.receiveEach { stun.trySend(it.payload.remaining()) } }
        return SharedPorts(SharedQuic(shared.handles.first, shared), shared.handles.second, stun)
    }

    private suspend fun serving(server: SharedPorts): QuicListener =
        assertIs<QuicServe.Serving<QuicListener>>(
            serveQuicOnCore(server.socket.quic, platformTlsConfig(), options, memory = leakedMemory()),
        ).value

    private suspend fun dial(
        client: SharedPorts,
        server: SharedPorts,
    ): QuicConnection {
        val at = SocketAddress(IpAddress(LOOPBACK), Port(server.socket.localAddress.port.number))
        return connectQuicOnCore(client.socket.quic, at, Host("localhost"), options, WAIT, memory = leakedMemory())
            .getOrElse { throw AssertionError("the client on the shared port did not connect: $it") }
    }

    /** A STUN Binding request sent from [from]'s socket arrives on [to]'s STUN branch, not its QUIC one. */
    private suspend fun assertStunCrosses(
        from: SharedPorts,
        to: SharedPorts,
    ) {
        from.stunHandle.send(to.socket.localAddress, stunRequest())
        assertEquals(STUN_REQUEST.size, withTimeout(WAIT) { to.stun.receive() }, "the STUN request reached the STUN handle whole")
    }

    private fun stunRequest(): ReadBuffer = bytes(STUN_REQUEST)

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        val WAIT = 10.seconds
        val options =
            QuicOptions(
                applicationProtocols = listOf(ApplicationProtocol("test")),
                peerVerification = PeerVerification.Skipped,
                idleTimeout = IdleTimeout.After(10.seconds),
            )

        /** A STUN Binding request (RFC 8489): type 0x0001, no attributes, the magic cookie, a 12-byte transaction id. */
        val STUN_REQUEST =
            byteArrayOf(0x00, 0x01, 0x00, 0x00, 0x21, 0x12, 0xA4.toByte(), 0x42) + ByteArray(12) { (it + 1).toByte() }
    }
}

private const val SHARED_PAYLOAD = 5_000

/** [channel], claimed for one connect of a test's own: no other QUIC user holds it. */
internal fun lentChannelOf(channel: AnyPeerDatagramChannel): LentChannel =
    assertIs<Claimed.Lent>(LentChannels.claim(channel), "a test's channel is free").channel

/** A stream of [connection] echoes round [round]'s bytes. */
internal suspend fun assertSharedPortEchoes(
    connection: QuicConnection,
    round: Int,
) {
    val sent = ByteArray(SHARED_PAYLOAD) { (it + round).toByte() }
    val echoed =
        connection
            .openStream {
                assertIs<StreamWrite.Written>(send.seam.writeAndFree(bytes(sent), SendEnd.Finish))
                val got = ReceivedBytes(SHARED_PAYLOAD)
                assertEquals<ScopedRead.NoData>(
                    ScopedRead.End.PeerFinished,
                    withTimeout(10.seconds) { receive.seam.readEach { got.add(it) } },
                )
                got.toByteArray()
            }.getOrElse { throw AssertionError("no stream was opened: $it") }
    assertContentEquals(sent, echoed, "round $round echoed")
}

/** A server's handler: a bidirectional stream's bytes go back on it. */
internal suspend fun sharedPortEcho(incoming: QuicIncomingStream) {
    when (incoming) {
        is QuicStream -> incoming.receive.seam.readEach { incoming.send.seam.write(it) }
        is QuicReceiveStream -> incoming.seam.readEach { }
    }
}

private fun bytes(content: ByteArray): ReadBuffer =
    BufferFactory.deterministic().allocate(content.size.bytes).apply {
        writeBytes(content)
        resetForRead()
    }
