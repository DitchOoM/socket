@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.network.NetworkId
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.conn.MoveAsk
import com.ditchoom.quic.quiche.core.conn.MoveRefusal
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.LentDrop
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.UdpSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * Who a lent client's channel admits: its one peer, in either of the forms a dual-stack socket reports it in, and no
 * one else, each stranger's datagram counted as dropped. A move asked of it is refused at once, typed.
 */
class CoreLentPeerTests {
    @Test
    fun aClientAndAServerOnDualStackWildcardChannelsEchoOverIpv4() =
        recordedBlocking {
            // The wildcard bind of each platform: dual-stack `::` where the platform has it, so IPv4 arrives mapped.
            val server = UdpSocket.bind(bufferFactory = leakedMemory()).shareQuic(this)
            val client = UdpSocket.bind(bufferFactory = leakedMemory()).shareQuic(this)
            val (listener, handlers) = echoingListener(server.quic)
            val loops = LoopSet(1, clock = realClock, stack = testNetStack)
            try {
                val lent = lentClient(client.quic, server.localAddress.port.number, loops)
                assertSharedPortEchoes(lent.connection.public(), 0)
                assertEquals(0L, lent.lentDrops(LentDrop.Foreign), "the server's datagrams were taken as its peer's")
                lent.connection.closeNow(QuicError.NoError)
            } finally {
                loops.close()
                handlers.cancel()
                listener.closeAll()
                server.close()
                client.close()
            }
        }

    @Test
    fun aStrangersDatagramIsDroppedAndCountedAndAMoveIsRefusedTyped() =
        recordedBlocking {
            val (listener, handlers) = echoingOwnedListener()
            val shared =
                UdpSocket
                    .bind(
                        BindTo.at(IpAddress(LENT_LOOPBACK), LocalPort.Ephemeral),
                        bufferFactory = leakedMemory(),
                    ).shareQuic(this)
            val stranger = UdpSocket.bind(BindTo.at(IpAddress(LENT_LOOPBACK), LocalPort.Ephemeral), bufferFactory = leakedMemory())
            val loops = LoopSet(1, clock = realClock, stack = testNetStack)
            try {
                val lent = lentClient(shared.quic, listener.port.number, loops)
                stranger.send(
                    shared.localAddress,
                    BufferFactory.deterministic().allocate(STRANGER.bytes).apply {
                        writeByte(0x40)
                        repeat(STRANGER - 1) { writeByte(0) }
                        resetForRead()
                    },
                )
                assertTrue(eventually { lent.lentDrops(LentDrop.Foreign) == 1L }, "the stranger's datagram was counted")
                assertSharedPortEchoes(lent.connection.public(), 0)
                val asked = lent.parts.migrate(PathKey(4, 0, 0L, 0x7F000001L), RttPrior.CONFIGURED, NetworkId.Unidentified)
                assertEquals<MoveRefusal>(MoveRefusal.SocketLent, assertIs<MoveAsk.Refused>(asked).why)
                lent.connection.closeNow(QuicError.NoError)
            } finally {
                loops.close()
                stranger.close()
                handlers.cancel()
                listener.closeAll()
                shared.close()
            }
        }

    private companion object {
        const val STRANGER = 30
    }
}
