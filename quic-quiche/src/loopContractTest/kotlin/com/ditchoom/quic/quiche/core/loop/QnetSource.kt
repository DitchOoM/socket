package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.io.loop.testkit.PollSource
import com.ditchoom.quic.quiche.NetShim
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.testing.pathKeyOf
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.NativeIo
import com.ditchoom.quic.quiche.core.udp.NativeOpened
import com.ditchoom.quic.quiche.core.udp.NativeSocket
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBatchResult
import com.ditchoom.quic.quiche.core.udp.ReceiveBuffer
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SendBatchResult
import com.ditchoom.quic.quiche.core.udp.SocketPeer
import com.ditchoom.quic.tuning.UdpBatching

/**
 * A `qnet` UDP socket on loopback as a [PollSource]: readable once its connected twin has sent it a datagram, always
 * writable. What the native poller (kqueue, epoll) watches in production.
 */
internal class QnetSource(
    private val shim: NetShim,
) : PollSource {
    private val server = open(SocketPeer.Unconnected)
    private val client = open(SocketPeer.Connected(server.local))
    private val serverIo = io(server)
    private val clientIo = io(client)
    private val send = SendBatch(nativeBytes(DATAGRAM), BatchLimits(1, DATAGRAM))
    private val received = ReceiveBatch(FixedPool(BATCH) { ReceiveBuffer(it, nativeBytes(DATAGRAM)) }, BatchLimits(BATCH, DATAGRAM))

    override val ref: SocketRef = descriptorRef { serverIo.descriptor() }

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

    private fun open(peer: SocketPeer): NativeSocket =
        when (
            val opened =
                NativeSocket.open(
                    shim,
                    nativeBytes(NativeSocket.SPEC_BYTES),
                    pathKeyOf("127.0.0.1", 0),
                    peer,
                    0,
                    0,
                    UdpBatching.Newest,
                    BATCH,
                )
        ) {
            is NativeOpened.Opened -> opened.socket
            is NativeOpened.Refused -> throw AssertionError("qnet refused a loopback socket: ${opened.refusal}")
            is NativeOpened.LayoutMismatch -> throw AssertionError("qnet's spec layout differs: ${opened.mismatch.reported}")
        }

    private fun io(socket: NativeSocket): NativeIo =
        NativeIo(
            shim,
            socket,
            listOf(nativeBytes(NativeIo.SEND_RECORD * BATCH)),
            nativeBytes(NativeIo.RECV_RECORD * NativeIo.MAX_RECEIVE),
        )

    private companion object {
        const val DATAGRAM = 1500
        const val BATCH = 8
    }
}
