@file:OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.core.udp.SocketPeer
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.link.NativeLinks
import com.ditchoom.quic.quiche.link.nativeLinks
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.udp.DarwinDatagramEngine
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.Opened
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What Apple's native stack opens links with: [DarwinDatagramEngine], whose any-peer socket the loop's own poller watches by descriptor
 * and whose connected socket is a Network.framework connection that calls back.
 */
class AppleNativeLinksTests {
    private val loopback = PeerKey.v4(0, 0x7F000001L)
    private val buffers = SocketBuffers(receiveBytes = 1 shl 20, sendBytes = 1 shl 20)

    @Test
    fun anAnyPeerSocketIsWatchedByDescriptorAndAConnectedOneCallsBack() {
        val links = assertIs<NativeLinks>(nativeLinks(assertIs<NetStack.Native>(testNetStack)))
        assertIs<DarwinDatagramEngine>(links.engine)
        val server =
            assertIs<Opened.Link>(
                links.engine.open(specOf(loopback, SocketPeer.Unconnected, buffers, links.clients, NetworkBinding.DefaultRoute)),
            )
        try {
            assertTrue(assertIs<LinkWaits.Readiness>(server.link.waits).fd >= 0)
            assertEquals(SocketProbe.Open, links.probe(server.link))
            val peer = PeerKey.v4(server.local.port, 0x7F000001L)
            val client =
                assertIs<Opened.Link>(
                    links.engine.open(specOf(loopback, SocketPeer.Connected(peer), buffers, links.clients, NetworkBinding.DefaultRoute)),
                )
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
}
