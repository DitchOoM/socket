package com.ditchoom.udp

import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketAddress
import java.net.SocketOption
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.MembershipKey
import java.nio.channels.spi.SelectorProvider

/** A JDK datagram channel with no socket: a test says what its receive and its close do. */
internal abstract class StubDatagramChannel : DatagramChannel(SelectorProvider.provider()) {
    override fun implConfigureBlocking(block: Boolean) = Unit

    override fun supportedOptions(): Set<SocketOption<*>> = emptySet()

    override fun <T : Any?> getOption(name: SocketOption<T>): T = throw UnsupportedOperationException()

    override fun <T : Any?> setOption(
        name: SocketOption<T>,
        value: T,
    ): DatagramChannel = this

    override fun bind(local: SocketAddress?): DatagramChannel = this

    override fun socket() = throw UnsupportedOperationException()

    override fun isConnected(): Boolean = false

    override fun connect(remote: SocketAddress): DatagramChannel = this

    override fun disconnect(): DatagramChannel = this

    override fun getRemoteAddress(): SocketAddress? = throw UnsupportedOperationException()

    override fun getLocalAddress(): SocketAddress = InetSocketAddress("127.0.0.1", 1)

    override fun send(
        src: ByteBuffer,
        target: SocketAddress,
    ): Int = 0

    override fun read(dst: ByteBuffer): Int = 0

    override fun read(
        dsts: Array<out ByteBuffer>,
        offset: Int,
        length: Int,
    ): Long = 0

    override fun write(src: ByteBuffer): Int = 0

    override fun write(
        srcs: Array<out ByteBuffer>,
        offset: Int,
        length: Int,
    ): Long = 0

    override fun join(
        group: java.net.InetAddress,
        interf: NetworkInterface,
    ): MembershipKey = throw UnsupportedOperationException()

    override fun join(
        group: java.net.InetAddress,
        interf: NetworkInterface,
        source: java.net.InetAddress,
    ): MembershipKey = throw UnsupportedOperationException()
}
