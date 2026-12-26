package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.io.loop.testkit.PollSource
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.core.edge.LinkedSocket
import com.ditchoom.quic.quiche.core.edge.io
import com.ditchoom.quic.quiche.core.edge.specOf
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.testing.pathKeyOf
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBatchResult
import com.ditchoom.quic.quiche.core.udp.ReceiveBuffer
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SendBatchResult
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.core.udp.SocketPeer
import com.ditchoom.quic.quiche.link.LinkBatchIo
import com.ditchoom.quic.quiche.link.LinkLedger
import com.ditchoom.quic.quiche.link.ReceiveSlab
import com.ditchoom.quic.quiche.link.nativeLinks
import com.ditchoom.quic.quiche.toPathKey
import com.ditchoom.quic.tuning.UdpBatching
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
    private val client = open(SocketPeer.Connected(server.second.local.toPathKey()))
    private val serverIo = server.first
    private val clientIo = client.first
    private val send = SendBatch(nativeBytes(DATAGRAM), BatchLimits(1, DATAGRAM))
    private val received = ReceiveBatch(FixedPool(BATCH) { ReceiveBuffer(it, nativeBytes(DATAGRAM)) }, BatchLimits(BATCH, DATAGRAM))

    override val ref: SocketRef = descriptorRef { (serverIo.carryingWaits() as LinkWaits.Readiness).fd }

    override fun fill() {
        send.commit(DATAGRAM / 2, 0L, SendTarget.ConnectedPeer)
        when (val sent = clientIo.send(send)) {
            SendBatchResult.AllTaken -> Unit
            is SendBatchResult.Partial -> throw AssertionError("loopback refused a datagram: ${sent.why}")
        }
    }

    override fun drain() {
        while (true) {
            val got = serverIo.receive(received)
            received.release()
            when (got) {
                ReceiveBatchResult.Got, ReceiveBatchResult.GotWithBacklog -> Unit
                ReceiveBatchResult.GotLast, ReceiveBatchResult.Nothing -> return
                is ReceiveBatchResult.Failed -> throw AssertionError("loopback read failed: ${got.error}")
            }
        }
    }

    override fun close() {
        clientIo.close()
        serverIo.close()
    }

    private fun open(peer: SocketPeer): Pair<LinkBatchIo, Opened.Link> {
        val spec = specOf(pathKeyOf("127.0.0.1", 0), peer, SocketBuffers.Default, links.clients)
        val opened =
            when (val made = links.engine.open(spec)) {
                is Opened.Link -> made
                is Opened.Refused -> throw AssertionError("qnet refused a loopback socket: ${made.refusal}")
            }
        val slab = ReceiveSlab(nativeBytes(BATCH * DATAGRAM), BATCH, DATAGRAM)
        return LinkedSocket(opened, links, peer, SocketBuffers.Default, UdpBatching.Newest, links.clients).io(slab, LinkLedger()) {} to
            opened
    }

    private companion object {
        const val DATAGRAM = 1500
        const val BATCH = 8
    }
}
