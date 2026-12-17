@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.ChannelWait
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.LinkWaits
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import kotlin.test.assertIs
import kotlin.test.fail

internal fun selectableOf(wait: ChannelWait): java.nio.channels.SelectableChannel = wait.channel()

/** A selector over the link's JDK channel: the loop's wait. */
private class SelectorWaiter(
    private val link: DatagramLink,
    private val boundMillis: Long = 30_000,
) : LinkWaiter {
    private val selector: Selector = Selector.open()
    private var key: SelectionKey = register()

    private fun register(): SelectionKey {
        val waits = link.waits
        assertIs<LinkWaits.Channel>(waits)
        return selectableOf(waits.channel).register(selector, SelectionKey.OP_READ)
    }

    override fun awaitReadable() {
        if (selector.select(boundMillis) == 0) fail("nothing became readable in $boundMillis ms")
        selector.selectedKeys().clear()
    }

    override fun awaitReadableOrWoken() {
        selector.select(boundMillis)
        selector.selectedKeys().clear()
    }

    override fun wake() {
        selector.wakeup()
    }

    // A channel registered with a selector is not really closed until it is deregistered, and the new one binds the same port.
    override fun beforeReopen() {
        key.cancel()
        selector.selectNow()
    }

    override fun afterReopen() {
        key = register()
    }

    override fun close() = selector.close()
}

internal actual fun waiterFor(link: DatagramLink): LinkWaiter = SelectorWaiter(link)

internal actual val linkTestFactory: BufferFactory = BufferFactory.Default

internal actual fun hostHasIpv6Loopback(): Boolean =
    java.net.NetworkInterface.getNetworkInterfaces().asSequence().any { nif ->
        nif.isLoopback && nif.inetAddresses.asSequence().any { it is java.net.Inet6Address && it.isLoopbackAddress }
    }
