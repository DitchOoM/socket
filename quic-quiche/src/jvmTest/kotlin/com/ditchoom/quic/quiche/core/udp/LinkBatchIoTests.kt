package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.quic.quiche.link.LinkLedger
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.edge.LinkedSocket
import com.ditchoom.quic.quiche.core.edge.io
import com.ditchoom.quic.quiche.core.edge.specOf
import com.ditchoom.quic.quiche.core.ready.jdkStackOfThisRuntime
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.link.LinkBatchIo
import com.ditchoom.quic.quiche.link.ReceiveSlab
import com.ditchoom.quic.quiche.link.channelOf
import com.ditchoom.quic.quiche.link.jdkLinks
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.Opened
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
@OptIn(InternalDatagramLoopApi::class)
class LinkBatchIoTests {
    private val opened = ArrayList<DatagramChannel>()
    private val slab = ReceiveSlab(nativeBytes(SLOTS * DATAGRAM), SLOTS, DATAGRAM)

    @AfterTest
    fun closeAll() = opened.forEach { it.close() }

    private fun server(): DatagramChannel = DatagramChannel.open().apply { bind(InetSocketAddress("127.0.0.1", 0)) }.also { opened += it }

    private val links = jdkLinks(jdkStackOfThisRuntime())

    /** A client's io over a link of the JDK engine connected to [peer]; its carrying channel is read off its waits. */
    private fun client(peer: InetSocketAddress): LinkBatchIo {
        val path = SocketPeer.Connected(peer.toPathKey())
        val spec = specOf(LOOPBACK_ANY, path, SocketBuffers.Default, links.clients)
        val made = assertIs<Opened.Link>(links.engine.open(spec))
        return LinkedSocket(made, links, path, SocketBuffers.Default, UdpBatching.Newest, links.clients).io(slab, LinkLedger()) {}
    }

    @Test
    fun aSecondSocketIsALinkOnAPortOfItsOwnAndThePromotionLeavesTheOldOneReadUntilItIsClosed() {
        val io = client(server().localAddress as InetSocketAddress)
        val first = channelOf(io.carryingWaits())
        val firstPort = ((first as java.nio.channels.NetworkChannel).localAddress as InetSocketAddress).port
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
        val io = client(server().localAddress as InetSocketAddress)
        assertIs<Beside.Opened>(io.openBeside(LOOPBACK_ANY, SocketTicket(1), SocketPin.Default))
        val earlier = channelOf(io.secondWaits())
        assertIs<Beside.Opened>(io.openBeside(LOOPBACK_ANY, SocketTicket(2), SocketPin.Default))
        assertTrue(!earlier.isOpen, "the earlier second socket stayed open")
        io.close()
    }

    @Test
    fun aClosedCarryingSocketProbesClosed() {
        val io = client(server().localAddress as InetSocketAddress)
        val first = channelOf(io.carryingWaits())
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
