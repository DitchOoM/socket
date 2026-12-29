package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.testkit.PollSource
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.core.edge.LinkedSocket
import com.ditchoom.quic.quiche.core.edge.SocketRoutes
import com.ditchoom.quic.quiche.core.edge.io
import com.ditchoom.quic.quiche.core.edge.specOf
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.testing.peerKeyOf
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.BatchSent
import com.ditchoom.quic.quiche.core.udp.ReadRoom
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.core.udp.SocketPeer
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.link.HeldLinks
import com.ditchoom.quic.quiche.link.LinkLedger
import com.ditchoom.quic.quiche.link.nativeLinks
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.Opened

/**
 * A `qnet` UDP socket on loopback as a [PollSource]: readable once its connected twin has sent it a datagram, always
 * writable. What the native poller (kqueue, epoll) watches in production.
 */
@OptIn(InternalDatagramLoopApi::class)
internal class QnetSource(
    stack: NetStack.Native,
) : PollSource {
    private val links = nativeLinks(stack)
    private val server = open(SocketPeer.Unconnected)
    private val client = open(SocketPeer.Connected(server.second.local))
    private val serverIo = server.first
    private val clientIo = client.first
    private val send = SendBatch(nativeBytes(DATAGRAM), BatchLimits(1, DATAGRAM))
    private val received = ReceiveBatch(nativeBytes(BATCH * DATAGRAM), BatchLimits(BATCH, DATAGRAM))

    override val ref: SocketRef = descriptorRef { (serverIo.carryingWaits() as LinkWaits.Readiness).fd }

    override fun fill() {
        send.commit(DATAGRAM / 2, 0L, SendTarget.ConnectedPeer)
        when (val sent = clientIo.send(send)) {
            BatchSent.All -> Unit
            is BatchSent.UpTo -> throw AssertionError("loopback refused a datagram: ${sent.why}")
            is BatchSent.Replaced -> throw AssertionError("nothing moves this socket")
        }
    }

    override fun drain() {
        while (true) {
            val got = serverIo.receive(SocketTicket.FIRST, received)
            val room = received.room()
            received.release()
            when (got) {
                is ReceiveResult.Got -> if (room != ReadRoom.Used) return
                is ReceiveResult.Backlog -> Unit
                is ReceiveResult.Empty -> return
                is ReceiveResult.Refused -> throw AssertionError("loopback read failed: ${got.refusal}")
                is ReceiveResult.PeerRefused -> throw AssertionError("loopback read failed: ${got.why}")
            }
        }
    }

    override fun close() {
        clientIo.close()
        serverIo.close()
    }

    private fun open(peer: SocketPeer): Pair<HeldLinks, Opened.Link> {
        val spec = specOf(peerKeyOf("127.0.0.1", 0), peer, SocketBuffers.Default, links.clients, NetworkBinding.DefaultRoute)
        val opened =
            when (val made = links.engine.open(spec)) {
                is Opened.Link -> made
                is Opened.Refused -> throw AssertionError("qnet refused a loopback socket: ${made.refusal}")
            }
        return LinkedSocket(
            opened,
            links,
            peer,
            SocketBuffers.Default,
            UdpBatching.Newest,
            links.clients,
            NetworkBinding.DefaultRoute,
            SocketRoutes.OfTheSystem,
        ).io(LinkLedger()) {
        } to
            opened
    }

    private companion object {
        const val DATAGRAM = 1500
        const val BATCH = 8
    }
}
