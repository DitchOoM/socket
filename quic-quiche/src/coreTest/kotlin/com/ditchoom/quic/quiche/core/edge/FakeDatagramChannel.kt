@file:OptIn(ExperimentalDatagramApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.outcome.getOrElse
import com.ditchoom.testkit.net.FakeDatagramPort
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.BufferMemory
import com.ditchoom.transport.datagram.DatagramCapabilities
import com.ditchoom.transport.datagram.DatagramCapability
import com.ditchoom.transport.datagram.DatagramSendOptions
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.channels.ClosedReceiveChannelException

/** A [FakeDatagramPort] of a [FakeNetwork] as the datagram channel QUIC runs over: what a test hands `serveQuicOnCore` and `connectQuicOnCore`. */
internal class FakeDatagramChannel private constructor(
    private val net: FakeNetwork,
    private val port: FakeDatagramPort,
    override val localAddress: SocketAddress,
) : AnyPeerDatagramChannel {
    private var open = true

    override val isOpen: Boolean get() = open

    override val capabilities: DatagramCapabilities = DatagramCapabilities { set(DatagramCapability.SendBuffers, BufferMemory.NativeOnly) }

    override val maxPayload: ByteCount get() = MAX_DATAGRAM.bytes

    override val delivery: DatagramDelivery = DatagramDelivery.Raw

    private val lender = DatagramLender()

    override val inARow = InlineRun()

    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep =
        try {
            val arrived = port.receive()
            val bytes = BufferPool.io.allocate(arrived.payload.remaining().bytes)
            bytes.write(arrived.payload)
            bytes.resetForRead()
            val from = UdpSocket.resolve(Host(net.addressOf(arrived.fromHost)), Port(arrived.fromPort)).getOrElse { error("$it") }
            try {
                lender.lend(bytes, from, Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown, handler)
            } finally {
                bytes.freeNativeMemory()
            }
        } catch (_: ClosedReceiveChannelException) {
            DatagramReceipt.Closed()
        }

    override fun send(
        to: SocketAddress,
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend {
        if (!open) return DatagramSend.Dropped.Closed
        port.send(payload, to.ip.toString(), to.port.number)
        return DatagramSend.Sent
    }

    override fun close() {
        open = false
        port.close()
    }

    companion object {
        private const val MAX_DATAGRAM = 1_452

        /** [port] as a channel QUIC runs over; its addresses are the platform's own resolved ones, which the QUIC core encodes. */
        suspend fun over(
            net: FakeNetwork,
            port: FakeDatagramPort,
        ): FakeDatagramChannel =
            FakeDatagramChannel(
                net,
                port,
                UdpSocket.resolve(Host(net.addressOf(port.host)), Port(port.port)).getOrElse {
                    error("$it")
                },
            )
    }
}
