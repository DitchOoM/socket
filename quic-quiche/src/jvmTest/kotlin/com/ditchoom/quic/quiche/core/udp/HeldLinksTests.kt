package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.quiche.core.edge.LinkedSocket
import com.ditchoom.quic.quiche.core.edge.SocketRoutes
import com.ditchoom.quic.quiche.core.edge.io
import com.ditchoom.quic.quiche.core.edge.specOf
import com.ditchoom.quic.quiche.core.ready.jdkStackOfThisRuntime
import com.ditchoom.quic.quiche.core.udp.LeftWrites
import com.ditchoom.quic.quiche.link.HeldLinks
import com.ditchoom.quic.quiche.link.LinkLedger
import com.ditchoom.quic.quiche.link.channelOf
import com.ditchoom.quic.quiche.link.jdkLinks
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.transport.NetworkBinding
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
class HeldLinksTests {
    private val opened = ArrayList<DatagramChannel>()

    @AfterTest
    fun closeAll() = opened.forEach { it.close() }

    private fun server(): DatagramChannel = DatagramChannel.open().apply { bind(InetSocketAddress("127.0.0.1", 0)) }.also { opened += it }

    private val links = jdkLinks(jdkStackOfThisRuntime())

    /** A client's io over a link of the JDK engine connected to [peer]; its carrying channel is read off its waits. */
    private fun client(peer: InetSocketAddress): HeldLinks {
        val path = SocketPeer.Connected(peer.toPeerKey())
        val spec = specOf(LOOPBACK_ANY, path, SocketBuffers.Default, links.clients, NetworkBinding.DefaultRoute)
        val made = assertIs<Opened.Link>(links.engine.open(spec))
        return LinkedSocket(
            made,
            links,
            path,
            SocketBuffers.Default,
            UdpBatching.Newest,
            links.clients,
            NetworkBinding.DefaultRoute,
            SocketRoutes.OfTheSystem,
        ).io(LinkLedger()) {
        }
    }

    @Test
    fun aSecondSocketIsALinkOnAPortOfItsOwnAndThePromotionLeavesTheOldOneReadUntilItIsClosed() {
        val io = client(server().localAddress as InetSocketAddress)
        val first = channelOf(io.carryingWaits())
        val firstPort = ((first as java.nio.channels.NetworkChannel).localAddress as InetSocketAddress).port
        val beside = assertIs<Beside.Opened>(io.open(SocketTicket(1), LOOPBACK_ANY, SocketPin.Default))
        assertNotEquals(firstPort, beside.local.port, "the second socket shares the first one's port")
        val second = channelOf(io.waitsOf(SocketTicket(1)))
        assertTrue(second.isOpen && first.isOpen)
        assertEquals(first, channelOf(io.carryingWaits()), "the carrying socket changed before the promotion")
        io.carry(SocketTicket(1), LeftWrites.Never)
        assertEquals(second, channelOf(io.carryingWaits()), "the second socket does not carry after the promotion")
        assertTrue(first.isOpen, "the old socket was closed at the promotion, not by the drain")
        io.close(SocketTicket.FIRST)
        assertTrue(!first.isOpen, "the left socket was left open by the drain's end")
        assertEquals(SocketProbe.Open, io.probe())
        io.close()
        assertTrue(!second.isOpen)
        assertEquals(SocketProbe.Closed, io.probe())
    }

    @Test
    fun aSocketOpenedBesideAnotherLeavesItOpenAndTheCloseTakesBoth() {
        val io = client(server().localAddress as InetSocketAddress)
        assertIs<Beside.Opened>(io.open(SocketTicket(1), LOOPBACK_ANY, SocketPin.Default))
        val earlier = channelOf(io.waitsOf(SocketTicket(1)))
        assertIs<Beside.Opened>(io.open(SocketTicket(2), LOOPBACK_ANY, SocketPin.Default))
        val later = channelOf(io.waitsOf(SocketTicket(2)))
        assertTrue(earlier.isOpen && later.isOpen, "a socket opened beside closed another: who asks says how many there are")
        io.close()
        assertTrue(!earlier.isOpen && !later.isOpen, "a socket outlived its endpoint")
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
        val LOOPBACK_ANY = PeerKey.v4(0, 0x7F000001L)
    }
}
