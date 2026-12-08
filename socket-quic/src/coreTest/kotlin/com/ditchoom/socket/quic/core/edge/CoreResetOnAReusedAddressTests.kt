@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.AddressedDatagramChannel
import com.ditchoom.buffer.flow.DatagramSendOptions
import com.ditchoom.buffer.flow.ExperimentalDatagramApi
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.SocketAddress
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.socket.quic.QuicCloseChoice
import com.ditchoom.socket.quic.QuicResumptionOutcome
import com.ditchoom.socket.quic.core.demux.withCoreEchoServer
import com.ditchoom.socket.quic.core.testing.platformQuicheApi
import com.ditchoom.socket.quic.network
import com.ditchoom.socket.quic.session.QuicSessionMemory
import com.ditchoom.socket.quic.session.QuicSessionStore
import com.ditchoom.socket.quic.session.QuicSessionTicketState
import com.ditchoom.socket.testkit.flight.recordedBlocking
import com.ditchoom.socket.udp.UdpSocket
import com.ditchoom.socket.udp.demultiplex
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertIs

/**
 * A connection on the client address and port of one that just closed handshakes, though the server answers the closed
 * one's late packet with a stateless reset (RFC 9000 §10.3) that reaches the new one first. The reset carries the token
 * of the closed connection's first server id, the token that connection's handshake gave and its ticket remembers; the
 * new connection resumes with that ticket and must not take the token (RFC 9000 §7.4.1).
 *
 * Forced order, every step awaited on a fact: the first connection echoes and holds its ticket, closes, and the server
 * lets its ids go, which it does only after the drain that follows the close (RFC 9000 §10.2.2), not when the connection
 * ends for its callers; its last short-header datagram, sent again from the same port, then draws a reset of its own,
 * which waits in the lent channel's queue; only then does the second connection start on that channel, so it reads the
 * reset before the server's Initial.
 */
class CoreResetOnAReusedAddressTests {
    @Test
    fun aConnectionOnTheAddressOfOneJustClosedHandshakesThoughItsLatePacketDrewAReset() =
        recordedBlocking {
            val store = QuicSessionStore.InMemory(QuicSessionMemory())
            val ended = CompletableDeferred<CoreConnection>()
            withCoreEchoServer(onAccepted = { ended.complete(it) }) { server ->
                val shared = UdpSocket.bind(LENT_LOOPBACK, 0, bufferFactory = BufferFactory.network()).demultiplex(this)
                val channel = LastShortHeader(shared.quic)
                try {
                    val first = connectOn(channel, server.port, store)
                    val payload = Random(FIRST_SEED).nextBytes(PAYLOAD)
                    assertContentEquals(payload, echoOver(first.connection.openStream(), payload), "the first connection echoes")
                    val ticket = first.connection.sessionTicket
                    withTimeout(LENT_WAIT) { ticket.filterIsInstance<QuicSessionTicketState.Issued>().first() }
                    first.connection.public().close(QuicCloseChoice.Immediate())
                    // The server's scope is cancelled once its demux unrouted the connection's ids, after the drain.
                    val serverSide = ended.await()
                    withTimeout(LENT_WAIT) { serverSide.coroutineContext.job.join() }

                    // The first connection's repeated closes may have drawn resets already: this one is the resent datagram's.
                    val before = server.counts.resetsSent
                    channel.sendLastAgain()
                    withTimeout(LENT_WAIT) { while (server.counts.resetsSent == before) yield() }

                    val second = connectOn(channel, server.port, store)
                    try {
                        assertIs<QuicResumptionOutcome.Resumed>(second.connection.resumption, "the second connection resumed")
                        val again = Random(SECOND_SEED).nextBytes(PAYLOAD)
                        assertContentEquals(again, echoOver(second.connection.openStream(), again), "the second connection echoes")
                    } finally {
                        second.connection.public().close(QuicCloseChoice.Immediate())
                    }
                } finally {
                    shared.close()
                }
            }
        }

    private suspend fun connectOn(
        channel: AddressedDatagramChannel,
        port: Int,
        store: QuicSessionStore,
    ): CoreClient =
        coreConnect(
            host = LENT_LOOPBACK,
            port = port,
            serverName = "localhost",
            options = coreTestOptions.copy(sessionStore = store),
            factory = BufferFactory.network(),
            api = platformQuicheApi(),
            deadline = ConnectDeadline.after(LENT_WAIT),
            readPolicy = ReadPolicy.Bounded(LENT_WAIT),
            writePolicy = WritePolicy.Bounded(LENT_WAIT),
            ride = ClientRide.Lent(lentChannelOf(channel)),
        )

    /** [inner], keeping a copy of the last short-header datagram sent and where to, to send it again. */
    private class LastShortHeader(
        private val inner: AddressedDatagramChannel,
    ) : AddressedDatagramChannel by inner {
        private var last = ByteArray(0)
        private var to: SocketAddress? = null

        override suspend fun send(
            payload: ReadBuffer,
            to: SocketAddress,
            options: DatagramSendOptions,
        ) {
            val at = payload.position()
            val bytes = payload.readByteArray(payload.remaining())
            payload.position(at)
            if (bytes.isNotEmpty() && bytes[0].toInt() and LONG_HEADER == 0) {
                last = bytes
                this.to = to
            }
            inner.send(payload, to, options)
        }

        suspend fun sendLastAgain() {
            val destination = checkNotNull(to) { "no short-header datagram was sent" }
            val again = BufferFactory.network().allocate(last.size)
            again.writeBytes(last)
            again.resetForRead()
            inner.send(again, destination, DatagramSendOptions.Default)
        }
    }

    private companion object {
        const val PAYLOAD = 1_000
        const val FIRST_SEED = 1
        const val SECOND_SEED = 2
        const val LONG_HEADER = 0x80
    }
}
