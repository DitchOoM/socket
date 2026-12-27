@file:OptIn(ExperimentalDatagramApi::class, InternalDatagramLoopApi::class, InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.testsuite.mainthread

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.outcome.getOrElse
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.udp.DatagramEngines
import com.ditchoom.udp.EngineFound
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.LoopEnd
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * UDP, every public step on the main-like thread: an addressed bind, a connected channel to
 * `localhost` (so it resolves a name), a send each way, both receives, both closes.
 */
class UdpMainThreadSafetyTest {
    @Test
    fun bindConnectSendReceiveClose() =
        runOnMainLike {
            val server = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            assertOnMainLike("UdpSocket.bind")
            val client = UdpSocket.connect(Dial("localhost", server.localAddress.port.number))
            assertOnMainLike("UdpSocket.connect")
            try {
                client.send(text("ping"))
                val request = assertIs<CopiedReceive.Received>(server.receiveCopied())
                assertOnMainLike("receive")
                assertEquals("ping", request.datagram.payload.utf8())
                server.send(request.datagram.peer, text("pong"))
                request.datagram.payload.freeIfNeeded()
                val reply = assertIs<CopiedReceive.Received>(client.receiveCopied())
                assertEquals("pong", reply.datagram.payload.utf8())
                reply.datagram.payload.freeIfNeeded()
            } finally {
                client.close()
                server.close()
            }
            assertOnMainLike("close")
        }

    @Test
    fun resolveAName() =
        runOnMainLike {
            UdpSocket.resolve(Host("localhost"), Port(9)).getOrElse { error("$it") }
            assertOnMainLike("UdpSocket.resolve")
        }

    /** The engine of this host and loops over it, asked for where an application starts: whatever loads a library or opens a poller does it elsewhere. */
    @Test
    fun askForTheEngineAndHostAMachineOnItsLoops() =
        runOnMainLike {
            val ready = assertIs<EngineFound.Ready>(DatagramEngines.ofThisHost(BufferFactory.deterministic()))
            ready.engine.networkChanged()
            val loops = ready.loops(TransportConfig.Default.clocks.monotonic)
            val flushed = CompletableDeferred<Unit>()
            val ended = CompletableDeferred<LoopEnd>()
            val loop = loops.host(FlushedOnce(flushed)) { ended.complete(it) }
            flushed.await()
            loop.close()
            assertEquals<Any>(LoopEnd.Closed, ended.await())
            assertSame(ShutdownReport.Clean, loops.close(Shutdown.Graceful()))
            assertOnMainLike("DatagramLoops")
        }

    private class FlushedOnce(
        private val flushed: CompletableDeferred<Unit>,
    ) : DatagramMachine {
        override fun onReady(
            peer: PeerKey,
            on: PeerKey,
            info: LinkInfo,
            now: Nanos,
        ) = Unit

        override fun onDatagram(
            d: Arrived,
            now: Nanos,
        ) = Unit

        override fun onCut(
            from: PeerKey,
            on: PeerKey,
            now: Nanos,
        ) = Unit

        override fun onPeerRefused(
            peer: PeerKey,
            on: PeerKey,
            why: DatagramRefusal.PeerRefusal,
            now: Nanos,
        ) = Unit

        override fun onLinkLost(
            on: PeerKey,
            why: DatagramRefusal.LinkRefusal,
            now: Nanos,
        ) = Unit

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake {
            flushed.complete(Unit)
            return DatagramWake.Idle
        }
    }

    private fun text(s: String): PlatformBuffer =
        BufferFactory.deterministic().allocate(s.length.bytes).apply {
            writeText(s)
            resetForRead()
        }

    private fun PlatformBuffer.utf8(): String = readText(remaining())
}
