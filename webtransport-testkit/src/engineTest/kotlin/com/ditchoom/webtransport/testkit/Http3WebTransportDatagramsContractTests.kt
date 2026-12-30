@file:OptIn(ExperimentalIoApi::class)

package com.ditchoom.webtransport.testkit

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.testkit.contract.DatagramsContract
import com.ditchoom.io.testkit.contract.DatagramsRig
import com.ditchoom.io.testkit.contract.FullQueue
import com.ditchoom.io.testkit.contract.ReceiverPort
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.testkit.flight.recordedBlocking
import kotlin.test.AfterTest

/**
 * The `Datagrams` contract on a WebTransport session's datagrams, over the real HTTP/3 engine on quiche: the client session sends
 * as a one-peer endpoint behind its Quarter Stream ID, the server session receives. Only the client loop's thread
 * drains the connection's send queue, so the contract fills the queue on that thread. The queue is the QUIC connection's, whose own contract rig awaits the
 * core's room event; a session cannot reach that event, so this rig asserts the full queue only.
 */
class Http3WebTransportDatagramsContractTests : DatagramsContract() {
    private val rigs = ArrayList<Http3WebTransportRig>()

    override suspend fun rig(): DatagramsRig {
        val rig = Http3WebTransportRig().also { rigs += it }
        val sessions = rig.sessions()
        val dialed = rig.dialed()
        val client = sessions.client.datagrams
        val server = sessions.server.datagrams
        return object : DatagramsRig {
            override val sender: Datagrams.OnePeer = client
            override val receiver: Datagrams.OnePeer = server
            override val senderAsSeenByReceiver: SocketAddress = server.peer
            override val fullQueue: FullQueue =
                FullQueue.CanBeForcedRoomIsAnotherRigs(DatagramOptions.Default.sendQueueLen, dialed.dispatcher)
            override val receiverPort: ReceiverPort = ReceiverPort.NoneOfItsOwn

            override fun send(payload: ReadBuffer): DatagramSend = client.send(payload)

            override fun close() {
                client.close()
                server.close()
            }
        }
    }

    @AfterTest
    fun closeSessions() {
        recordedBlocking { for (rig in rigs.toList()) rig.close() }
        rigs.clear()
    }
}
