@file:OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.quiche.core.testing.nativeStack
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.LeftWrites
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.core.udp.SocketPeer
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.core.udp.SocketProbe
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.link.LinkLedger
import com.ditchoom.quic.quiche.link.NativeLinks
import com.ditchoom.quic.quiche.link.nativeLinks
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.Opened
import com.ditchoom.udp.QnetDatagramEngine
import org.junit.Assume.assumeTrue
import java.lang.invoke.MethodHandle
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
    private val loopback = PeerKey.v4(0, 0x7F000001L)
    private val buffers = SocketBuffers(receiveBytes = 1 shl 20, sendBytes = 1 shl 20)

    private fun peer(): DatagramChannel = DatagramChannel.open().apply { bind(InetSocketAddress("127.0.0.1", 0)) }

    private fun pathOf(channel: DatagramChannel) = (channel.localAddress as InetSocketAddress).let { PeerKey.v4(it.port, 0x7F000001L) }

    @Test
    fun theNativeStackOpensClientLinksWithTheQnetEngineWatchedByDescriptor() {
        val links = assertIs<NativeLinks>(nativeLinks(nativeStack(NativeLinksJvmTests::class)))
        assertIs<QnetDatagramEngine>(links.engine)
        val server = peer()
        try {
            val spec = specOf(loopback, SocketPeer.Connected(pathOf(server)), buffers, links.clients, NetworkBinding.DefaultRoute)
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
        val links = assertIs<NativeLinks>(nativeLinks(nativeStack(NativeLinksJvmTests::class)))
        val server = peer()
        try {
            val peerPath = SocketPeer.Connected(pathOf(server))
            val opened =
                assertIs<Opened.Link>(links.engine.open(specOf(loopback, peerPath, buffers, links.clients, NetworkBinding.DefaultRoute)))
            val io =
                LinkedSocket(
                    opened,
                    links,
                    peerPath,
                    buffers,
                    UdpBatching.Newest,
                    links.clients,
                    NetworkBinding.DefaultRoute,
                    SocketRoutes.OfTheSystem,
                ).io(LinkLedger()) {}
            val firstPort = opened.local.port
            val beside = assertIs<Beside.Opened>(io.open(SocketTicket(1), loopback, SocketPin.Default))
            assertNotEquals(firstPort, beside.local.port, "the second socket shares the first one's port")
            io.carry(SocketTicket(1), LeftWrites.Never)
            io.close(SocketTicket.FIRST)
            io.close()
            assertEquals(SocketProbe.Closed, io.probe())
        } finally {
            server.close()
        }
    }

    /**
     * A closed link's descriptor number may be another socket's by the time the link is asked about. The closed link must still
     * probe as closed, never as the socket that holds its number.
     *
     * The reuse is forced, not waited for: after the close, `dup2` puts one of our own sockets onto exactly the closed number.
     * Where `dup2` cannot be called the test is skipped by name ([Dup2.Unavailable]), never passed.
     */
    @Test
    fun aClosedLinkProbesClosedWhileAnotherSocketHoldsItsDescriptorNumber() {
        val dup2 =
            when (val reach = Dup2.reach()) {
                is Dup2.Available -> reach
                is Dup2.Unavailable -> {
                    assumeTrue("dup2 is not reachable on this lane: ${reach.reason}", false)
                    return
                }
            }
        val links = assertIs<NativeLinks>(nativeLinks(nativeStack(NativeLinksJvmTests::class)))
        val server = peer()
        try {
            val peerPath = SocketPeer.Connected(pathOf(server))
            val first =
                assertIs<Opened.Link>(links.engine.open(specOf(loopback, peerPath, buffers, links.clients, NetworkBinding.DefaultRoute)))
            val firstFd = assertIs<LinkWaits.Readiness>(first.link.waits).fd
            val ours =
                assertIs<Opened.Link>(links.engine.open(specOf(loopback, peerPath, buffers, links.clients, NetworkBinding.DefaultRoute)))
            try {
                val oursFd = assertIs<LinkWaits.Readiness>(ours.link.waits).fd
                first.link.close()
                assertEquals(firstFd, dup2.dup2(oursFd, firstFd), "dup2 did not put our socket on the closed link's number")
                try {
                    assertEquals(SocketProbe.Closed, links.probe(first.link))
                    assertEquals(SocketProbe.Open, links.probe(ours.link))
                } finally {
                    // The copy of our socket on the closed number: ours to close, the original closes with its link.
                    dup2.close(firstFd)
                }
            } finally {
                ours.link.close()
            }
        } finally {
            server.close()
        }
    }

    /** Whether libc's `dup2` can be called from this test JVM, and the calls if so. */
    private sealed interface Dup2 {
        class Available(
            private val dup2: MethodHandle,
            private val close: MethodHandle,
        ) : Dup2 {
            fun dup2(
                from: Int,
                to: Int,
            ): Int = dup2.invokeWithArguments(from, to) as Int

            fun close(fd: Int): Int = close.invokeWithArguments(fd) as Int
        }

        class Unavailable(
            val reason: String,
        ) : Dup2

        companion object {
            /**
             * libc through the JDK's foreign linker, reached by reflection because the test classes target JDK 17: the JNI lanes on
             * JDK 21 and newer reach it the same way as the FFM lanes. A launcher older than 21 has no such linker.
             */
            fun reach(): Dup2 {
                val linker =
                    try {
                        Class.forName("java.lang.foreign.Linker")
                    } catch (_: ClassNotFoundException) {
                        return Unavailable("the launcher (JDK ${Runtime.version().feature()}) has no java.lang.foreign (JDK 21+)")
                    }
                val symbolLookup = Class.forName("java.lang.foreign.SymbolLookup")
                val descriptor = Class.forName("java.lang.foreign.FunctionDescriptor")
                val layout = Class.forName("java.lang.foreign.MemoryLayout")
                val memorySegment = Class.forName("java.lang.foreign.MemorySegment")
                val int = Class.forName("java.lang.foreign.ValueLayout").getField("JAVA_INT").get(null)
                val nativeLinker = linker.getMethod("nativeLinker").invoke(null)
                val lookup = linker.getMethod("defaultLookup").invoke(nativeLinker)
                val find = symbolLookup.getMethod("find", String::class.java)
                val option = Class.forName("java.lang.foreign.Linker\$Option")
                val optionNone =
                    java.lang.reflect.Array
                        .newInstance(option, 0)
                val handle = linker.getMethod("downcallHandle", memorySegment, descriptor, optionNone.javaClass)
                val of =
                    descriptor.getMethod(
                        "of",
                        layout,
                        java.lang.reflect.Array
                            .newInstance(layout, 0)
                            .javaClass,
                    )

                fun bind(
                    name: String,
                    arguments: Int,
                ): MethodHandle {
                    val symbol =
                        (find.invoke(lookup, name) as java.util.Optional<*>).orElse(null)
                            ?: error("libc has no $name")
                    val layouts =
                        java.lang.reflect.Array
                            .newInstance(layout, arguments)
                    for (i in 0 until arguments) {
                        java.lang.reflect.Array
                            .set(layouts, i, int)
                    }
                    return handle.invoke(nativeLinker, symbol, of.invoke(null, int, layouts), optionNone) as MethodHandle
                }
                return try {
                    Available(bind("dup2", 2), bind("close", 1))
                } catch (refused: ReflectiveOperationException) {
                    Unavailable("the foreign linker is there but refused: $refused")
                } catch (refused: IllegalStateException) {
                    Unavailable("libc's dup2 is not found: ${refused.message}")
                }
            }
        }
    }

    private companion object {
        const val SLOTS = 8
        const val DATAGRAM = 1500
    }
}
