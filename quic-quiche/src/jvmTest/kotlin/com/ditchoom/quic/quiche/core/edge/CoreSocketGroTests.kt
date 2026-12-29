package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.ReceiveBatching
import com.ditchoom.io.datagram.SendBatching
import com.ditchoom.quic.quiche.core.testing.assumeNativeStack
import com.ditchoom.quic.quiche.core.testing.nativeStack
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.core.udp.SocketPeer
import com.ditchoom.quic.quiche.core.udp.toPeerKey
import com.ditchoom.quic.quiche.link.ClientSockets
import com.ditchoom.quic.quiche.link.nativeLinks
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.Opened
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The batching a core client or server is given reaches the sockets it opens: one datagram per call is one in each direction, and a batching
 * that never segments neither sends `UDP_SEGMENT` groups nor receives `UDP_GRO` coalesced datagrams.
 */
@OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)
class CoreSocketGroTests {
    @Test
    fun oneDatagramPerCallIsOneDatagramPerCallEachWay() {
        val opened = open(UdpBatching.OneDatagramPerCall)
        try {
            assertIs<SendBatching.OneByOne>(opened.link.capability.send)
            assertIs<ReceiveBatching.OneByOne>(opened.link.capability.receive)
        } finally {
            opened.link.close()
        }
    }

    @Test
    fun withoutSegmentsNeitherSendsSegmentsNorReceivesCoalesced() {
        val opened = open(UdpBatching.WithoutSegments)
        try {
            assertTrue(opened.link.capability.send !is SendBatching.Segmented)
            assertTrue(opened.link.capability.receive !is ReceiveBatching.Coalesced)
        } finally {
            opened.link.close()
        }
    }

    private fun open(batching: UdpBatching): Opened.Link {
        assumeNativeStack()
        val links = nativeLinks(nativeStack(CoreSocketGroTests::class))
        val spec =
            specOf(
                InetSocketAddress("::1", 0).toPeerKey(),
                SocketPeer.Unconnected,
                SocketBuffers.Default,
                ClientSockets.ConnectedToPeer,
                NetworkBinding.DefaultRoute,
                batching = batching,
            )
        return assertIs<Opened.Link>(links.engine.open(spec))
    }
}
