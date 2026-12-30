@file:OptIn(ExperimentalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.datagram.DatagramNegotiation
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.testkit.contract.DatagramNegotiationContract
import com.ditchoom.io.testkit.contract.DatagramNegotiationRig
import com.ditchoom.io.testkit.contract.DatagramsContract
import com.ditchoom.io.testkit.contract.DatagramsRig
import com.ditchoom.io.testkit.contract.FullQueue
import com.ditchoom.io.testkit.contract.ReceiverPort
import com.ditchoom.io.testkit.contract.negotiated
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.testkit.flight.recordedBlocking
import kotlin.test.AfterTest

/**
 * The `Datagrams` contract on QUIC's datagrams (RFC 9221) over a real quiche pair on this platform: the client's connection sends
 * as a one-peer endpoint, the server's connection receives. Only the client loop's thread drains the send queue, so the
 * contract fills the queue on that thread.
 */
class QuicDatagramsContractTests : DatagramsContract() {
    private val rigs = ArrayList<QuicStreamContractRig>()

    override suspend fun rig(): DatagramsRig {
        val rig = QuicStreamContractRig().also { rigs += it }
        val (negotiatedClient, negotiatedServer) = rig.datagramPair()
        val client = negotiatedClient.datagrams.negotiated()
        val server = negotiatedServer.datagrams.negotiated()
        return object : DatagramsRig {
            override val sender: Datagrams.OnePeer = client
            override val receiver: Datagrams.OnePeer = server
            override val senderAsSeenByReceiver: SocketAddress = server.peer
            override val fullQueue: FullQueue =
                FullQueue.CanBeForced(DatagramOptions.Default.sendQueueLen, negotiatedClient.dispatcher)
            override val receiverPort: ReceiverPort = ReceiverPort.NoneOfItsOwn

            override fun send(payload: ReadBuffer): DatagramSend = client.send(payload)

            // The core's own room event: the send queue's low-water wake.
            override suspend fun awaitRoom() = (client as CoreDatagramChannel).awaitRoom()

            override fun close() {
                client.close()
                server.close()
            }
        }
    }

    @AfterTest
    fun closeConnections() {
        recordedBlocking { for (rig in rigs.toList()) rig.close() }
        rigs.clear()
    }
}

/**
 * The `DatagramNegotiation` contract on a real quiche pair: a client whose server carries datagrams is negotiated, and one whose
 * server sends no `max_datagram_frame_size` is not.
 */
class QuicDatagramNegotiationContractTests : DatagramNegotiationContract() {
    private val rigs = ArrayList<QuicStreamContractRig>()

    override suspend fun rig(): DatagramNegotiationRig {
        val rig = QuicStreamContractRig().also { rigs += it }
        val (carrying, plain) = rig.datagramNegotiations()
        return object : DatagramNegotiationRig {
            override val carrying: DatagramNegotiation = carrying.datagrams
            override val notCarrying: DatagramNegotiation = plain.datagrams

            // The connections close with their fixture, after the test.
            override suspend fun close() = Unit
        }
    }

    @AfterTest
    fun closeConnections() {
        recordedBlocking { for (rig in rigs.toList()) rig.close() }
        rigs.clear()
    }
}
