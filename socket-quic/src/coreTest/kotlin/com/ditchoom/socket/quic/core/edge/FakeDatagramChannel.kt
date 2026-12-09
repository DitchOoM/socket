@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.socket.quic.network
import com.ditchoom.socket.testkit.net.FakeDatagramPort
import com.ditchoom.socket.testkit.net.FakeNetwork
import com.ditchoom.socket.udp.AddressedDatagramChannel
import com.ditchoom.socket.udp.Datagram
import com.ditchoom.socket.udp.DatagramCapabilities
import com.ditchoom.socket.udp.DatagramReadResult
import com.ditchoom.socket.udp.DatagramSendOptions
import com.ditchoom.socket.udp.ExperimentalDatagramApi
import com.ditchoom.socket.udp.SocketAddress
import com.ditchoom.socket.udp.UdpSocket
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

    override val maxWritableSize: Int get() = MAX_DATAGRAM

    override suspend fun receive(): DatagramReadResult =
        try {
            val arrived = port.receive()
            val bytes = BufferFactory.network().allocate(arrived.payload.remaining())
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
