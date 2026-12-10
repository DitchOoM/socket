package com.ditchoom.transport.loop

import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * Why a UDP close on the loop frees its port a moment after it returns, not on return: the JDK closes a channel
 * registered with a selector only when that selector next selects, and only the loop selects. If this ever starts
 * passing the other way, a close can free the port before it returns, and the UDP close's documentation can say so.
 */
class RegisteredChannelCloseTests {
    @Test
    fun aRegisteredChannelsPortIsHeldAfterCloseUntilItsSelectorSelects() {
        val selector = Selector.open()
        val first = DatagramChannel.open(StandardProtocolFamily.INET)
        first.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).configureBlocking(false)
        val at = first.localAddress
        first.register(selector, SelectionKey.OP_READ)
        first.close()
        assertFailsWith<BindException>("the JDK freed a registered channel's port on close") {
            DatagramChannel.open(StandardProtocolFamily.INET).use { it.bind(at) }
        }
        selector.selectNow()
        DatagramChannel.open(StandardProtocolFamily.INET).use { it.bind(at) }
        selector.close()
    }
}
