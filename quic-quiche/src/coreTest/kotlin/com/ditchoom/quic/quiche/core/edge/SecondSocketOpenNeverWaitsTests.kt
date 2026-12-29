@file:OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.quiche.core.loop.platformLinks
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.LeftWrites
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.core.udp.SocketPeer
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.link.LinkLedger
import com.ditchoom.quic.quiche.link.NativeLinks
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.udp.DatagramEngine
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.LinkSpec
import com.ditchoom.udp.Opened
import kotlinx.coroutines.channels.Channel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

/**
 * A client's second socket is opened on its loop's thread, which every connection of that loop shares: with this platform's own engine it
 * is asked for without waiting, never by the call that may wait for the platform (Network.framework's was seen to take 7 s). One that is
 * still being made wakes the loop once there is news of it.
 */
open class SecondSocketOpenNeverWaitsTests {
    /** The stack the sockets are opened on: this process's. A JVM holds the JDK's too, as Windows runs on it. */
    internal open val stack: NetStack get() = testNetStack

    private val loopback = PeerKey.v4(0, 0x7F000001L)
    private val buffers = SocketBuffers(receiveBytes = 1 shl 18, sendBytes = 1 shl 18)

    /** This platform's engine, whose waiting call is for the first socket only. */
    private class OffTheLoopOnly(
        private val real: DatagramEngine,
    ) : DatagramEngine by real {
        override fun open(spec: LinkSpec): Opened = throw AssertionError("a second socket was opened by the call that may wait")
    }

    @Test
    fun aSecondSocketIsAskedForWithoutWaitingAndWakesTheLoopWhenItIsMade() =
        recordedBlocking {
            moving { io, wakes, first ->
                var beside = io.open(SocketTicket(1), loopback, SocketPin.Default)
                while (beside === Beside.Arriving) {
                    wakes.receive()
                    beside = io.settle(SocketTicket(1))
                }
                assertNotEquals(first.port, assertIs<Beside.Opened>(beside).local.port, "the second socket shares the first one's port")
                io.carry(SocketTicket(1), LeftWrites.Never)
                io.close(SocketTicket.FIRST)
            }
        }

    /** A move given up while its socket is made: the socket is let go, and the next one opens. */
    @Test
    fun aSecondSocketGivenUpWhileItIsMadeLeavesRoomForTheNext() =
        recordedBlocking {
            moving { io, wakes, _ ->
                io.open(SocketTicket(1), loopback, SocketPin.Default)
                io.close(SocketTicket(1))
                assertEquals<Beside>(Beside.Unsupported, io.settle(SocketTicket(1)), "nothing is being made any more")
                var beside = io.open(SocketTicket(2), loopback, SocketPin.Default)
                while (beside === Beside.Arriving) {
                    wakes.receive()
                    beside = io.settle(SocketTicket(2))
                }
                assertIs<Beside.Opened>(beside)
            }
        }

    private suspend fun moving(body: suspend (com.ditchoom.quic.quiche.link.HeldLinks, Channel<Unit>, PeerKey) -> Unit) {
        val links = stack.platformLinks()
        val server =
            assertIs<Opened.Link>(
                links.engine.open(specOf(loopback, SocketPeer.Unconnected, buffers, links.clients, NetworkBinding.DefaultRoute)),
            )
        try {
            val peer = SocketPeer.Connected(PeerKey.v4(server.local.port, 0x7F000001L))
            val first =
                assertIs<Opened.Link>(links.engine.open(specOf(loopback, peer, buffers, links.clients, NetworkBinding.DefaultRoute)))
            val onLoop = NativeLinks(OffTheLoopOnly(links.engine), links.probe, links.watch, links.clients)
            val wakes = Channel<Unit>(Channel.CONFLATED)
            val io =
                LinkedSocket(
                    first,
                    onLoop,
                    peer,
                    buffers,
                    UdpBatching.Newest,
                    links.clients,
                    NetworkBinding.DefaultRoute,
                    SocketRoutes.OfTheSystem,
                ).io(LinkLedger()) { wakes.trySend(Unit) }
            try {
                body(io, wakes, first.local)
            } finally {
                io.close()
            }
        } finally {
            server.link.close()
        }
    }

    private companion object {
        const val SLOTS = 8
        const val DATAGRAM = 1500
    }
}
