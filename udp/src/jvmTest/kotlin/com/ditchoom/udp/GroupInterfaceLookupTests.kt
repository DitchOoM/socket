@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.udp

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.SendOptions
import com.ditchoom.io.datagram.Via
import com.ditchoom.transport.NetworkBinding
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.net.SocketOption
import java.net.StandardSocketOptions
import java.nio.channels.DatagramChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The JDK takes milliseconds to find an interface by its index: a group link asks once for each it uses, not for each datagram. */
class GroupInterfaceLookupTests {
    /** Counts the interfaces it is told to send by, and refuses while [refuses]. */
    private class Told : StubDatagramChannel() {
        var set = 0
        var refuses = 0

        override fun <T : Any?> setOption(
            name: SocketOption<T>,
            value: T,
        ): DatagramChannel {
            if (name != StandardSocketOptions.IP_MULTICAST_IF) return this
            if (refuses > 0) {
                refuses--
                throw SocketException("Can't assign requested address")
            }
            set++
            return this
        }

        override fun implCloseSelectableChannel() = Unit

        override fun receive(dst: java.nio.ByteBuffer): java.net.SocketAddress? = null
    }

    private val loopback = NetworkInterface.getByInetAddress(InetAddress.getByName("127.0.0.1"))
    private val limits = InterfaceLimits { InterfaceMtus() }
    private val channel = Told()
    private var lookups = 0
    private var here = true
    private val joins =
        JdkMulticast.Joins(channel, LinkSpec.of(LinkBind.Group.of(GroupStack.V4), NetworkBinding.DefaultRoute), limits) {
            lookups++
            if (here) loopback else null
        }

    private fun by(index: Int) = SendOptions.Plain.via(Via.of(InterfaceIndex(index.toLong())))

    @Test
    fun datagramsThatAlternateBetweenInterfacesLookEachUpOnce() {
        repeat(100) { assertTrue(joins.prepare(by(1 + it % 5))) }
        assertEquals(100, channel.set, "every change is told to the socket")
        assertEquals(5, lookups)
    }

    @Test
    fun anInterfaceIsLookedUpAgainOnceTheNetworkChanged() {
        assertTrue(joins.prepare(by(1)))
        assertTrue(joins.prepare(by(2)))
        limits.changed()
        assertTrue(joins.prepare(by(1)))
        assertEquals(3, lookups)
    }

    @Test
    fun anInterfaceTheSystemDoesNotTakeAnyMoreIsLookedUpAgain() {
        assertTrue(joins.prepare(by(1)))
        assertTrue(joins.prepare(by(2)))
        channel.refuses = 1
        assertTrue(joins.prepare(by(1)), "it is there with another address")
        assertEquals(3, lookups)
        here = false
        channel.refuses = 1
        assertFalse(joins.prepare(by(2)), "it is gone")
        assertFalse(joins.prepare(by(2)), "and stays unknown")
    }
}
