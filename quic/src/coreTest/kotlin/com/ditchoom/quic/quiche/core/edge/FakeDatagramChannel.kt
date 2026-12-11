@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.quic.network
import com.ditchoom.testkit.net.FakeDatagramPort
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.SocketAddress
import com.ditchoom.udp.AddressedDatagramChannel
import com.ditchoom.udp.Datagram
import com.ditchoom.udp.DatagramCapabilities
import com.ditchoom.udp.DatagramReadResult
import com.ditchoom.udp.DatagramSendOptions
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.channels.ClosedReceiveChannelException

/** A [FakeDatagramPort] of a [FakeNetwork] as the datagram channel QUIC runs over: what a test hands `serveQuicOnCore` and `connectQuicOnCore`. */
internal class FakeDatagramChannel private constructor(
    private val net: FakeNetwork,
    private val port: FakeDatagramPort,
    override val localAddress: SocketAddress,
) : AddressedDatagramChannel {
    private var open = true

    override val isOpen: Boolean get() = open

    override val capabilities: DatagramCapabilities = DatagramCapabilities(requiresNativeMemoryBuffers = true)

    override val maxWritableSize: ByteCount get() = MAX_DATAGRAM.bytes

    override suspend fun receive(): DatagramReadResult =
        try {
            val arrived = port.receive()
            val bytes = BufferFactory.network().allocate(arrived.payload.remaining().bytes)
            bytes.write(arrived.payload)
            bytes.resetForRead()
            DatagramReadResult.Received(Datagram(bytes, UdpSocket.resolve(net.addressOf(arrived.fromHost), arrived.fromPort)))
        } catch (_: ClosedReceiveChannelException) {
            DatagramReadResult.Closed()
        }

    override suspend fun send(
        payload: ReadBuffer,
        to: SocketAddress,
        options: DatagramSendOptions,
    ) {
        port.send(payload, to.host, to.port)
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
        ): FakeDatagramChannel = FakeDatagramChannel(net, port, UdpSocket.resolve(net.addressOf(port.host), port.port))
    }
}
