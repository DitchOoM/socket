package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.SocketAddress
import com.ditchoom.address.Stack
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.testkit.udp.CopiedDatagram
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.DatagramSendOptions
import com.ditchoom.transport.datagram.HopLimitPreference
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.promise
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

/** What `dgram` does with a stack, a refused connect, a hop limit and an interface, where it is not what its name says. */
@OptIn(ExperimentalDatagramApi::class, DelicateCoroutinesApi::class)
class NodeSocketRulesTests {
    /** `udp4` hears no IPv6 sender, and Node says EINVAL to its send to one, after the send was answered as sent. */
    @Test
    fun aSocketOfBothFamiliesTalksToBoth() =
        onNode {
            using(BindTo.anyAddress(LocalPort.Ephemeral)) { both ->
                for (family in listOf(IpFamily.V4, IpFamily.V6)) {
                    using(BindTo.loopback(LocalPort.Ephemeral, family)) { one ->
                        assertSame(DatagramSend.Sent, one.send(SocketAddress(one.localAddress.ip, both.localAddress.port), byte()))
                        val heard = both.next()
                        assertEquals(one.localAddress, heard.peer)
                        assertSame(DatagramSend.Sent, both.send(heard.peer, byte()))
                        one.next()
                    }
                }
            }
        }

    /** A `udp6` wildcard takes the port's IPv4 half too unless it is told not to. */
    @Test
    fun aSocketOfIpv6AloneLeavesThePortsIpv4HalfFree() =
        onNode {
            using(BindTo.anyAddress(LocalPort.Ephemeral, Stack.V6Only)) { six ->
                using(BindTo.anyAddress(six.localAddress.port, Stack.V4Only)) { four ->
                    using(BindTo.loopback(LocalPort.Ephemeral)) { sender ->
                        sender.send(SocketAddress(IpAddress("127.0.0.1"), six.localAddress.port), byte())
                        four.next()
                    }
                }
            }
        }

    /** With a callback a refused connect is told there and nowhere else. No address is refused on every system, so the socket is scripted. */
    @Test
    fun aConnectTheSystemRefusesIsRefused() =
        onNode {
            val refusing: dynamic =
                js("({ on: function() {}, connect: function(port, address, callback) { callback({ code: 'EACCES' }) } })")
            val refused = assertFailsWith<UdpConnectException> { awaitConnect(refusing.unsafeCast<DgramSocket>(), 9, "255.255.255.255") }
            assertIs<UdpConnectError.NotPermitted>(refused.error)
        }

    /** `setTTL` is the socket's from then on, so a send that asks for no hop limit has to be given the system's own again. */
    @Test
    fun aHopLimitIsOneSendsAlone() =
        onNode {
            using(BindTo.loopback(LocalPort.Ephemeral)) { peer ->
                val socket = createDgramSocket(DgramKind.V4)
                val set = ArrayList<Int>()
                socket.asDynamic().setTTL = { ttl: Int -> set.add(ttl) }
                kotlin.coroutines.suspendCoroutine { bound -> socket.bind(0, "127.0.0.1") { bound.resumeWith(Result.success(Unit)) } }
                val channel = AnyPeerNodeDatagramChannel(socket)
                val nine = assertIs<HopLimitPreference.Hops.Made.Ok>(HopLimitPreference.Hops.of(9)).hops
                channel.send(peer.localAddress, byte())
                channel.send(peer.localAddress, byte(), DatagramSendOptions.Default.withHopLimit(nine))
                channel.send(peer.localAddress, byte(), DatagramSendOptions.Default.withHopLimit(nine))
                channel.send(peer.localAddress, byte())
                channel.close()
                assertEquals(listOf(9, if (nodePlatform() == "win32") 128 else 64), set)
            }
        }

    /** libuv takes an IPv6 interface from the zone of the text; an address without one joins on the default interface. */
    @Test
    fun anIpv6InterfaceIsNamedByItsZone() {
        val loopback =
            when (nodePlatform()) {
                "darwin" -> "lo0"
                "linux" -> "lo"
                else -> return
            }
        // A host with IPv6 off has no such address to name.
        val named = nodeInterfaceText(loopback, wantV6 = true) ?: return
        assertEquals("::%$loopback", named)
        assertEquals("127.0.0.1", nodeInterfaceText(loopback, wantV6 = false))
    }

    private fun onNode(block: suspend CoroutineScope.() -> Unit) = GlobalScope.promise { withTimeout(20_000) { block() } }

    private suspend fun using(
        at: BindTo,
        block: suspend (AnyPeerDatagramChannel) -> Unit,
    ) {
        val channel = UdpSocket.bind(at)
        try {
            block(channel)
        } finally {
            channel.close()
        }
    }

    private suspend fun AnyPeerDatagramChannel.next(): CopiedDatagram = assertIs<CopiedReceive.Received>(receiveCopied()).datagram

    private fun byte(): PlatformBuffer =
        BufferFactory.Default.allocate(1.bytes).also {
            it.writeByte(1)
            it.resetForRead()
        }
}
