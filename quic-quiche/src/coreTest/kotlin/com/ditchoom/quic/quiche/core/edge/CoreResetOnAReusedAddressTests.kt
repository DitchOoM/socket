@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.Clocks
import com.ditchoom.io.Deadline
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.session.QuicSessionMemory
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.DatagramSendOptions
import com.ditchoom.udp.UdpSocket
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

private val realClock = RealClock(RealTime.LoopbackSocket)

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
            val store = QuicSessionStore.InMemory(QuicSessionMemory(Clocks.System))
            val ended = CompletableDeferred<CoreConnection>()
            withCoreEchoServer(realClock, onAccepted = { ended.complete(it) }) { server ->
                val shared =
                    UdpSocket
                        .bind(
                            BindTo.at(IpAddress(LENT_LOOPBACK), LocalPort.Ephemeral),
                            bufferFactory = leakedMemory(),
                        ).shareQuic(this)
                val channel = LastShortHeader(shared.quic)
                try {
                    val first = connectOn(channel, server.port, store)
                    val payload = Random(FIRST_SEED).nextBytes(PAYLOAD)
                    assertContentEquals(payload, echoOver(first.connection.openStream(), payload), "the first connection echoes")
                    val ticket = first.connection.sessionTicket
                    withTimeout(LENT_WAIT) { ticket.filterIsInstance<QuicSessionTicketState.Issued>().first() }
                    first.connection.public().abort(QuicAppErrorCode(0))
                    // The server's scope is cancelled once its demux unrouted the connection's ids, after the drain.
                    val serverSide = ended.await()
                    withTimeout(LENT_WAIT) { serverSide.coroutineContext.job.join() }

                    // The first connection's repeated closes may have drawn resets already: this one is the resent datagram's.
                    val before = server.counts.resetsSent
                    channel.sendLastAgain()
                    withTimeout(LENT_WAIT) { while (server.counts.resetsSent == before) yield() }

                    // A close says so where a thread of ours was still inside the channel; what this test is about needs it out.
                    withTimeout(LENT_WAIT) { LentChannels.claimed.first { held -> held.none { it === channel } } }
                    val second = connectOn(channel, server.port, store)
                    try {
                        assertIs<QuicResumptionOutcome.Resumed>(second.connection.resumption, "the second connection resumed")
                        val again = Random(SECOND_SEED).nextBytes(PAYLOAD)
                        assertContentEquals(again, echoOver(second.connection.openStream(), again), "the second connection echoes")
                    } finally {
                        second.connection.public().abort(QuicAppErrorCode(0))
                    }
                } finally {
                    shared.close()
                }
            }
        }

    private suspend fun connectOn(
        channel: AnyPeerDatagramChannel,
        port: Int,
        store: QuicSessionStore,
    ): CoreClient =
        coreConnect(
            host = Host(LENT_LOOPBACK),
            port = port,
            identity = Host("localhost"),
            options = coreTestOptions.withSessionStore(store),
            factory = leakedMemory(),
            api = platformQuicheApi(),
            deadline = ConnectDeadline.after(LENT_WAIT, realClock.clocks),
            readPolicy = Deadline.Within(LENT_WAIT),
            writePolicy = Deadline.Within(LENT_WAIT),
            ride = ClientRide.Lent(lentChannelOf(channel)),
            loops = realClock.loops,
        )

    /** [inner], keeping a copy of the last short-header datagram sent and where to, to send it again. */
    private class LastShortHeader(
        private val inner: AnyPeerDatagramChannel,
    ) : AnyPeerDatagramChannel by inner {
        private var last = ByteArray(0)
        private var to: SocketAddress? = null

        // A delegating wrapper names the two-argument send too: delegation would hand it to [inner], past the three-argument one below.
        override fun send(
            to: SocketAddress,
            payload: ReadBuffer,
        ): DatagramSend = send(to, payload, DatagramSendOptions.Default)

        override fun send(
            to: SocketAddress,
            payload: ReadBuffer,
            options: DatagramSendOptions,
        ): DatagramSend {
            val at = payload.position()
            val bytes = payload.readByteArray(payload.remaining())
            payload.position(at)
            if (bytes.isNotEmpty() && bytes[0].toInt() and LONG_HEADER == 0) {
                last = bytes
                this.to = to
            }
            return inner.send(to, payload, options)
        }

        fun sendLastAgain() {
            val destination = checkNotNull(to) { "no short-header datagram was sent" }
            val again = BufferFactory.deterministic().allocate(last.size.bytes)
            again.writeBytes(last)
            again.resetForRead()
            inner.send(destination, again, DatagramSendOptions.Default)
        }
    }

    private companion object {
        const val PAYLOAD = 1_000
        const val FIRST_SEED = 1
        const val SECOND_SEED = 2
        const val LONG_HEADER = 0x80
    }
}
