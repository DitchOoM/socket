@file:OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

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
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.Opened
import com.ditchoom.udp.QnetDatagramEngine
import java.net.InetSocketAddress
import java.nio.channels.DatagramChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * What the JVM's native stack opens a client's links with: the qnet engine, whose links the loop's own poller watches by descriptor
 * (never the JDK selector), with a second socket a link of its own on a port of its own.
 */
class NativeLinksJvmTests {
    private val loopback = PathKey(family = 4, port = 0, hi = 0L, lo = 0x7F000001L)
    private val buffers = SocketBuffers(receiveBytes = 1 shl 20, sendBytes = 1 shl 20)

    private fun peer(): DatagramChannel = DatagramChannel.open().apply { bind(InetSocketAddress("127.0.0.1", 0)) }

    private fun pathOf(channel: DatagramChannel) = (channel.localAddress as InetSocketAddress).let { PathKey(4, it.port, 0L, 0x7F000001L) }

    @Test
    fun theNativeStackOpensClientLinksWithTheQnetEngineWatchedByDescriptor() {
        val links = assertIs<NativeLinks>(nativeLinks())
        assertIs<QnetDatagramEngine>(links.engine)
        val server = peer()
        try {
            val spec = specOf(loopback, SocketPeer.Connected(pathOf(server)), buffers, links.clients)
            val opened = assertIs<Opened.Link>(links.engine.open(spec))
            try {
                val waits = assertIs<LinkWaits.Readiness>(opened.link.waits)
                assertTrue(waits.fd >= 0)
                assertEquals(SocketProbe.Open, links.probe(opened.link))
            } finally {
                opened.link.close()
            }
            assertEquals(SocketProbe.Closed, links.probe(opened.link))
        } finally {
            server.close()
        }
    }

    @Test
    fun aSecondSocketIsALinkOfTheSameEngineOnAPortOfItsOwn() {
        val links = assertIs<NativeLinks>(nativeLinks())
        val server = peer()
        try {
            val peerPath = SocketPeer.Connected(pathOf(server))
            val opened = assertIs<Opened.Link>(links.engine.open(specOf(loopback, peerPath, buffers, links.clients)))
            val io =
                LinkedSocket(
                    opened,
                    links,
                    peerPath,
                    buffers,
                    UdpBatching.Newest,
                    links.clients,
                ).io(ReceiveSlab(nativeBytes(SLOTS * DATAGRAM), SLOTS, DATAGRAM)) {}
            val firstPort = opened.local.port
            val beside = assertIs<Beside.Opened>(io.openBeside(loopback, SocketTicket(1), SocketPin.Default))
            assertNotEquals(firstPort, beside.local.port, "the second socket shares the first one's port")
            io.promote()
            io.closeSecond()
            io.close()
            assertEquals(SocketProbe.Closed, io.probe())
        } finally {
            server.close()
        }
    }

    /**
     * A closed link's descriptor number is the next socket's: the kernel hands out the lowest free one. The closed link must still
     * probe as closed, never as the socket that took its number.
     *
     * The process runs other tests' sockets on other threads, so the number can be taken between the close and the next open.
     * Each round therefore opens sockets until one holds the closed number (the kernel's lowest-free order reaches it, or passes
     * it when another thread holds it, which starts a fresh round). The assertion is only made while one of ours holds it.
     */
    @Test
    fun aClosedLinkProbesClosedWhileAnotherSocketHoldsItsDescriptorNumber() {
        val links = assertIs<NativeLinks>(nativeLinks())
        val server = peer()
        try {
            val peerPath = SocketPeer.Connected(pathOf(server))
            var provedOnce = false
            var round = 0
            while (!provedOnce && round < ROUNDS) {
                round++
                val first = assertIs<Opened.Link>(links.engine.open(specOf(loopback, peerPath, buffers, links.clients)))
                val firstFd = assertIs<LinkWaits.Readiness>(first.link.waits).fd
                first.link.close()
                val held = ArrayList<Opened.Link>()
                try {
                    while (true) {
                        val next = assertIs<Opened.Link>(links.engine.open(specOf(loopback, peerPath, buffers, links.clients)))
                        held += next
                        val fd = assertIs<LinkWaits.Readiness>(next.link.waits).fd
                        if (fd == firstFd) {
                            assertEquals(SocketProbe.Closed, links.probe(first.link))
                            assertEquals(SocketProbe.Open, links.probe(next.link))
                            provedOnce = true
                            break
                        }
                        if (fd > firstFd) break
                    }
                } finally {
                    held.forEach { it.link.close() }
                }
            }
            assertTrue(provedOnce, "no round of $ROUNDS got a socket of ours onto the closed link's descriptor number")
        } finally {
            server.close()
        }
    }

    private companion object {
        const val SLOTS = 8
        const val ROUNDS = 64
        const val DATAGRAM = 1500
    }
}
