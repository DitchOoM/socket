@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class, InternalQnetApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.ChannelWait
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.transport.datagram.close
import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.QnetCalls
import com.ditchoom.udp.natives.QnetCodes
import com.ditchoom.udp.natives.qnetCallsOfThisRuntime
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

/** qnet's own poller over the link's descriptor (kqueue or epoll, as the QUIC loops use): the loop's wait for a link of [LinkWaits.Readiness]. */
private class QnetPollerWaiter(
    private val link: DatagramLink,
    private val calls: QnetCalls,
    private val boundNanos: Long = 30_000_000_000L,
) : LinkWaiter {
    private val poller = calls.pollerOpen(8).also { check(it > 0 || it < -4095) { "no poller: $it" } }
    private var watched = -1

    init {
        add()
    }

    private fun add() {
        val waits = link.waits
        check(waits is LinkWaits.Readiness) // not assertIs: that makes a message object on every call
        watched = waits.fd
        check(calls.pollerAdd(poller, watched, TOKEN) == 0)
    }

    private fun waitOnce(): Int = calls.pollerWait(poller, QnetCodes.QN_WAIT_TIMED, boundNanos)

    override fun awaitReadable() {
        // The count of ready sockets above the woken bit: zero ready and not woken is the bound passing.
        if (waitOnce() == 0) fail("nothing became readable in ${boundNanos / 1_000_000} ms")
    }

    override fun awaitReadableOrWoken() {
        waitOnce()
    }

    override fun wake() {
        calls.pollerWake(poller)
    }

    // The new socket has a new descriptor: the old one leaves the poller before it is closed.
    override fun beforeReopen() {
        calls.pollerRemove(poller, watched)
    }

    override fun afterReopen() = add()

    private var closed = false

    override fun close() {
        if (closed) return
        closed = true
        calls.pollerClose(poller)
    }

    private companion object {
        const val TOKEN = 1
    }
}

internal actual fun waiterFor(link: DatagramLink): LinkWaiter =
    when (link.waits) {
        is LinkWaits.Channel -> SelectorWaiter(link)
        is LinkWaits.Readiness -> QnetPollerWaiter(link, qnetCallsOfThisRuntime())
        is LinkWaits.Completions, is LinkWaits.Callbacks -> fail("no waiter for a link that waits on ${link.waits}")
    }

internal actual val linkTestFactory: BufferFactory = BufferFactory.deterministic()

internal actual fun hostHasIpv6Loopback(): Boolean =
    java.net.NetworkInterface.getNetworkInterfaces().asSequence().any { nif ->
        nif.isLoopback && nif.inetAddresses.asSequence().any { it is java.net.Inet6Address && it.isLoopbackAddress }
    }
