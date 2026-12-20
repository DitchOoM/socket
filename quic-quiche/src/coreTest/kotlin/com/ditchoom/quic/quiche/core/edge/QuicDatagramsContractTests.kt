@file:OptIn(ExperimentalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Datagrams
import com.ditchoom.io.testkit.contract.DatagramsContract
import com.ditchoom.io.testkit.contract.DatagramsRig
import com.ditchoom.io.testkit.contract.FullQueue
import com.ditchoom.testkit.flight.recordedBlocking
import kotlin.test.AfterTest

/**
 * The `Datagrams` contract on QUIC's datagrams (RFC 9221) over a real quiche pair on this platform: the client's connection sends
 * as a one-peer endpoint, the server's connection receives. The send queue has a fixed bound a sender can outrun, so the contract
 * forces the full queue.
 */
class QuicDatagramsContractTests : DatagramsContract() {
    private val rigs = ArrayList<QuicStreamContractRig>()

    override suspend fun rig(): DatagramsRig {
        val rig = QuicStreamContractRig().also { rigs += it }
        val (client, server) = rig.datagramPair()
        return object : DatagramsRig {
            override val sender: Datagrams.OnePeer = client.datagrams
            override val receiver: Datagrams.OnePeer = server.datagrams
            override val senderAsSeenByReceiver: SocketAddress = server.datagrams.peer
            override val fullQueue: FullQueue = FullQueue.CanBeForced

            override fun send(payload: ReadBuffer): DatagramSend = client.datagrams.send(payload)

            // The core's own room event: the send queue's low-water wake.
            override suspend fun awaitRoom() = (client.datagrams as CoreDatagramChannel).awaitRoom()

            override fun close() {
                client.datagrams.close()
                server.datagrams.close()
            }
        }
    }

    @AfterTest
    fun closeConnections() {
        recordedBlocking { for (rig in rigs.toList()) rig.close() }
        rigs.clear()
    }
}
