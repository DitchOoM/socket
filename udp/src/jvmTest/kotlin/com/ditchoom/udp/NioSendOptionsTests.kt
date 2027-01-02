package com.ditchoom.udp

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.transport.datagram.DatagramSendOptions
import com.ditchoom.transport.datagram.EcnPreference
import com.ditchoom.transport.datagram.close
import java.net.SocketOption
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import kotlin.test.Test
import kotlin.test.assertEquals

/** What a send asks for is that datagram's: the JDK's options are the socket's, so the send after it takes them back. */
class NioSendOptionsTests {
    private class Asked : StubDatagramChannel() {
        val tos = ArrayList<Any?>()

        override fun supportedOptions(): Set<SocketOption<*>> = setOf(StandardSocketOptions.IP_TOS)

        override fun <T : Any?> setOption(
            name: SocketOption<T>,
            value: T,
        ): DatagramChannel {
            tos += value
            return this
        }

        override fun implCloseSelectableChannel() = Unit

        override fun write(src: ByteBuffer): Int = src.remaining()

        override fun receive(dst: ByteBuffer): java.net.SocketAddress? = null
    }

    @Test
    fun aMarkIsOneSendsAlone() {
        val stub = Asked()
        val channel = OnePeerNioDatagramChannel(stub, SocketAddress(IpAddress("127.0.0.1"), Port(9)), LocalAddress.Unknown)
        val one = BufferFactory.Default.allocate(1.bytes)
        one.writeByte(1)
        one.resetForRead()
        channel.send(one)
        channel.send(one, DatagramSendOptions.Default.withEcn(EcnPreference.Ect0))
        channel.send(one, DatagramSendOptions.Default.withEcn(EcnPreference.Ect0))
        channel.send(one)
        channel.send(one)
        channel.close()
        assertEquals(listOf<Any?>(2, 0), stub.tos)
    }
}
