@file:OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.link.LinkLedger
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.core.udp.SocketPeer
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.link.NativeLinks
import com.ditchoom.quic.quiche.link.ReceiveSlab
import com.ditchoom.quic.quiche.link.nativeLinks
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.udp.DarwinDatagramEngine
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.Opened
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * What Apple's native stack opens links with: [DarwinDatagramEngine], whose any-peer socket the loop's own poller watches by descriptor
 * and whose connected socket is a Network.framework connection that calls back; a second socket is a connection of its own.
 */
class AppleNativeLinksTests {
    private val loopback = PathKey(family = 4, port = 0, hi = 0L, lo = 0x7F000001L)
    private val buffers = SocketBuffers(receiveBytes = 1 shl 20, sendBytes = 1 shl 20)

    @Test
    fun anAnyPeerSocketIsWatchedByDescriptorAndAConnectedOneCallsBack() {
        val links = assertIs<NativeLinks>(nativeLinks())
        assertIs<DarwinDatagramEngine>(links.engine)
        val server = assertIs<Opened.Link>(links.engine.open(specOf(loopback, SocketPeer.Unconnected, buffers, links.clients)))
        try {
            assertTrue(assertIs<LinkWaits.Readiness>(server.link.waits).fd >= 0)
            assertEquals(SocketProbe.Open, links.probe(server.link))
            val peer = PathKey(4, server.local.port, 0L, 0x7F000001L)
            val client = assertIs<Opened.Link>(links.engine.open(specOf(loopback, SocketPeer.Connected(peer), buffers, links.clients)))
            try {
                assertIs<LinkWaits.Callbacks>(client.link.waits)
                assertEquals(SocketProbe.Open, links.probe(client.link))
            } finally {
                client.link.close()
            }
            assertEquals(SocketProbe.Closed, links.probe(client.link))
        } finally {
            server.link.close()
        }
        assertEquals(SocketProbe.Closed, links.probe(server.link))
    }

    @Test
    fun aSecondSocketIsAConnectionOfItsOwnOnAPortOfItsOwn() {
        val links = assertIs<NativeLinks>(nativeLinks())
        val server = assertIs<Opened.Link>(links.engine.open(specOf(loopback, SocketPeer.Unconnected, buffers, links.clients)))
        try {
            val peerPath = SocketPeer.Connected(PathKey(4, server.local.port, 0L, 0x7F000001L))
            val opened = assertIs<Opened.Link>(links.engine.open(specOf(loopback, peerPath, buffers, links.clients)))
            val io =
                LinkedSocket(opened, links, peerPath, buffers, UdpBatching.Newest, links.clients)
                    .io(ReceiveSlab(nativeBytes(SLOTS * DATAGRAM), SLOTS, DATAGRAM), LinkLedger()) {}
            val firstPort = opened.local.port
            val beside = assertIs<Beside.Opened>(io.openBeside(loopback, SocketTicket(1), SocketPin.Default))
            assertNotEquals(firstPort, beside.local.port, "the second socket shares the first one's port")
            io.promote()
            io.closeSecond()
            io.close()
            assertEquals(SocketProbe.Closed, io.probe())
        } finally {
            server.link.close()
        }
    }

    private companion object {
        const val SLOTS = 8
        const val DATAGRAM = 1500
    }
}
