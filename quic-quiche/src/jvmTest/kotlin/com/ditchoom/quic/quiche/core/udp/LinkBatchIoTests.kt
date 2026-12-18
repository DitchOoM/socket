package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.link.ReceiveSlab
import com.ditchoom.quic.quiche.link.channelOf
import com.ditchoom.quic.quiche.link.linkOver
import java.net.InetSocketAddress
import java.nio.channels.DatagramChannel
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * A client's io over the JDK engine's links, on real sockets: the second socket is a link of its own on a port of its own
 * (no address is shared, no matter the platform), the old socket is read until the drain closes it, and the probe says
 * whether the carrying socket is still open.
 */
class LinkBatchIoTests {
    private val opened = ArrayList<DatagramChannel>()
    private val slab = ReceiveSlab(nativeBytes(SLOTS * DATAGRAM), SLOTS, DATAGRAM)

    @AfterTest
    fun closeAll() = opened.forEach { it.close() }

    private fun server(): DatagramChannel = DatagramChannel.open().apply { bind(InetSocketAddress("127.0.0.1", 0)) }.also { opened += it }

    private fun client(peer: InetSocketAddress): DatagramChannel =
        DatagramChannel
            .open()
            .apply {
                bind(InetSocketAddress("127.0.0.1", 0))
                connect(peer)
                configureBlocking(false)
            }.also { opened += it }

    @Test
    fun aSecondSocketIsALinkOnAPortOfItsOwnAndThePromotionLeavesTheOldOneReadUntilItIsClosed() {
        val first = client(server().localAddress as InetSocketAddress)
        val io = linkOver(first, slab)
        val firstPort = (first.localAddress as InetSocketAddress).port
        val beside = assertIs<Beside.Opened>(io.openBeside(LOOPBACK_ANY, SocketTicket(1), SocketPin.Default))
        assertNotEquals(firstPort, beside.local.port, "the second socket shares the first one's port")
        val second = channelOf(io.secondWaits())
        assertTrue(second.isOpen && first.isOpen)
        assertEquals(first, channelOf(io.carryingWaits()), "the carrying socket changed before the promotion")
        io.promote()
        assertEquals(second, channelOf(io.carryingWaits()), "the second socket does not carry after the promotion")
        assertTrue(first.isOpen, "the old socket was closed at the promotion, not by the drain")
        io.closeSecond()
        assertTrue(!first.isOpen, "the left socket was left open by the drain's end")
        assertEquals(SocketProbe.Open, io.probe())
        io.close()
        assertTrue(!second.isOpen)
        assertEquals(SocketProbe.Closed, io.probe())
    }

    @Test
    fun aSecondSocketOpenedWhileOneIsOpenClosesTheEarlierOne() {
        val io = linkOver(client(server().localAddress as InetSocketAddress), slab)
        assertIs<Beside.Opened>(io.openBeside(LOOPBACK_ANY, SocketTicket(1), SocketPin.Default))
        val earlier = channelOf(io.secondWaits())
        assertIs<Beside.Opened>(io.openBeside(LOOPBACK_ANY, SocketTicket(2), SocketPin.Default))
        assertTrue(!earlier.isOpen, "the earlier second socket stayed open")
        io.close()
    }

    @Test
    fun aClosedCarryingSocketProbesClosed() {
        val first = client(server().localAddress as InetSocketAddress)
        val io = linkOver(first, slab)
        assertEquals(SocketProbe.Open, io.probe())
        first.close()
        assertEquals(SocketProbe.Closed, io.probe())
    }

    private companion object {
        const val SLOTS = 4
        const val DATAGRAM = 1500
        val LOOPBACK_ANY = PathKey(family = 4, port = 0, hi = 0L, lo = 0x7F000001L)
    }
}
