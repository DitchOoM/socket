@file:OptIn(InternalDatagramLoopApi::class, InternalIoApi::class, InternalLinkLoopApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.InternalLinkLoopApi
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.LoopWake
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.quiche.core.loop.LoopIo
import com.ditchoom.quic.quiche.core.loop.platformLinks
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.core.udp.SocketPeer
import com.ditchoom.quic.quiche.link.NativeLinks
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.udp.DatagramEngine
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.LinkInTheMaking
import com.ditchoom.udp.LinkSpec
import com.ditchoom.udp.Opened
import com.ditchoom.udp.Opening
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A connect's first socket is opened on the setup lane, which every connect shares, and every connection's news of its network: while the
 * platform takes its time making the socket (up to 10 s on Apple) the lane is free.
 */
open class FirstSocketOpenNeverHoldsTheLaneTests {
    /** The stack the sockets are opened on: this process's. A JVM holds the JDK's too, as Windows runs on it. */
    internal open val stack: NetStack get() = testNetStack

    /** An engine that makes its next socket until [ready], and may not be asked to wait for it. */
    private class TakesItsTime(
        private val real: DatagramEngine,
    ) : DatagramEngine by real {
        val asked = CompletableDeferred<Unit>()
        val wake = LoopWake()
        var ready = false
        var abandoned = 0

        override fun open(spec: LinkSpec): Opened = throw AssertionError("the first socket was opened by the call that may wait")

        override fun openWithoutWaiting(spec: LinkSpec): Opening {
            if (asked.isCompleted) return real.openWithoutWaiting(spec)
            asked.complete(Unit)
            return Opening.Arriving(
                object : LinkInTheMaking {
                    override val waits: LinkWaits = LinkWaits.Callbacks(wake)

                    override fun settle(): Opening = if (ready) Opening.Settled(real.open(spec)) else Opening.Arriving(this)

                    override fun abandon() {
                        abandoned++
                    }
                },
            )
        }
    }

    private val platform by lazy { stack.platformLinks() }
    private val engine by lazy { TakesItsTime(platform.engine) }
    private val io = LoopIo { NativeLinks(engine, platform.probe, platform.watch, platform.clients) }

    private suspend fun open(): StackSocket =
        withContext(setupLane) {
            openClientLink(
                io,
                LOOPBACK,
                SocketPeer.Connected(PEER),
                SocketBuffers.Default,
                UdpBatching.Newest,
                FirstPin.Default,
                EVERY_ROUTE,
            )
        }

    @Test
    fun theLaneIsFreeWhileTheSocketIsBeingMade() =
        recordedBlocking {
            val opening = async { open() }
            engine.asked.await()
            withContext(setupLane) { engine.ready = true }
            engine.wake.fire()
            assertIs<StackSocket.Linked>(opening.await()).close()
        }

    @Test
    fun aConnectGivenUpMeanwhileLetsGoOfTheSocketBeingMade() =
        recordedBlocking {
            val opening = async { open() }
            engine.asked.await()
            withContext(setupLane) { }
            opening.cancelAndJoin()
            assertEquals(1, engine.abandoned)
        }

    private companion object {
        val LOOPBACK = PeerKey.v4(0, 0x7F000001L)
        val PEER = PeerKey.v4(9998, 0x7F000001L)
    }
}
