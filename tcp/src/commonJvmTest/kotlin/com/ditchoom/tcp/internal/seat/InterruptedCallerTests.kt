package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketOption
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.channels.spi.SelectorProvider
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A caller whose thread has an interrupt pending reads and writes: the connection stays open and the interrupt stays the caller's.
 * [AndroidsChannel] closes itself for such a caller exactly as Android's does; `InterruptedCallerInstrumentedTest` pins that on Android.
 */
class InterruptedCallerTests {
    private val channel = AndroidsChannel()
    private val seat = NioSeatChannel(channel)
    private val bytes = BufferFactory.Default.allocate(4.bytes)

    @AfterTest
    fun leaveNoInterrupt() {
        Thread.interrupted()
    }

    private fun interrupted(call: () -> Unit) {
        Thread.currentThread().interrupt()
        call()
        assertTrue(Thread.interrupted(), "the caller's interrupt was swallowed")
        assertTrue(channel.isOpen, "the caller's interrupt closed the connection")
    }

    @Test
    fun readsLeaveTheConnectionOpen() {
        interrupted { assertEquals(1, seat.read(bytes)) }
        interrupted { assertEquals(1, seat.discard()) }
    }

    @Test
    fun writesLeaveTheConnectionOpen() {
        val lone = arrayOf<ReadBuffer?>(bytes)
        val two = arrayOf<ReadBuffer?>(bytes, bytes)
        interrupted { assertEquals(1L, seat.write(lone, 1)) }
        interrupted { assertEquals(1L, seat.write(two, 2)) }
        interrupted { assertEquals(1L, seat.writeCapped(lone, 1, max = 4)) }
    }
}

/** Every call moves one byte between `begin()` and `end()`, as libcore's `SocketChannelImpl` does for non-blocking calls too. */
private class AndroidsChannel : SocketChannel(SelectorProvider.provider()) {
    private fun <R> call(result: R): R {
        var completed = false
        try {
            begin()
            completed = isOpen
            return result
        } finally {
            end(completed)
        }
    }

    override fun read(dst: ByteBuffer): Int = call(1)

    override fun read(
        dsts: Array<ByteBuffer>,
        offset: Int,
        length: Int,
    ): Long = call(1L)

    override fun write(src: ByteBuffer): Int = call(1)

    override fun write(
        srcs: Array<ByteBuffer>,
        offset: Int,
        length: Int,
    ): Long = call(1L)

    override fun implCloseSelectableChannel() = Unit

    override fun implConfigureBlocking(block: Boolean) = Unit

    override fun bind(local: SocketAddress?): SocketChannel = this

    override fun <T> setOption(
        name: SocketOption<T>,
        value: T,
    ): SocketChannel = this

    override fun <T> getOption(name: SocketOption<T>): T = error("no options")

    override fun supportedOptions(): Set<SocketOption<*>> = emptySet()

    override fun shutdownInput(): SocketChannel = this

    override fun shutdownOutput(): SocketChannel = this

    override fun socket(): Socket = Socket()

    override fun isConnected() = true

    override fun isConnectionPending() = false

    override fun connect(remote: SocketAddress?) = true

    override fun finishConnect() = true

    override fun getRemoteAddress(): SocketAddress? = null

    override fun getLocalAddress(): SocketAddress? = null
}
