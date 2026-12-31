@file:OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicSocketFault
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.SocketMemoryFailed
import com.ditchoom.quic.quiche.answered
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.demux.loopbackV4
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.loop.platformLinks
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.ready.jdkStackOfThisRuntime
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.link.NativeLinks
import com.ditchoom.quic.quiche.servedOrWhyNot
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.udp.DatagramEngine
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.LinkSpec
import com.ditchoom.udp.Opened
import com.ditchoom.udp.Opening
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * An owner exists from the moment a socket is open or a buffer made: a serve or a connect whose memory is refused answers that as a value,
 * wherever in its setup it is, and leaves neither a port nor a buffer held.
 */
class FailedServeClosesItsSocketTests {
    private val planted = IllegalStateException("planted")

    /** The network's memory, which refuses the [nth] buffer it is asked for, and every one after it. */
    private inner class RunsOutAt(
        private val nth: Int,
        private val real: RefusingFactory = RefusingFactory(planted),
    ) : BufferFactory by real {
        private val asked = AtomicInteger()

        val ranOut: Boolean get() = asked.get() >= nth

        fun unfreed(): Int = real.unfreed()

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            if (asked.incrementAndGet() >= nth) throw planted
            return real.allocate(size, byteOrder)
        }
    }

    @Test
    fun aServeWhoseReceiveMemoryCannotBeMadeClosesItsSocket() = failsAndCloses(testNetStack)

    /** The stack Windows runs on, held on every host. */
    @Test
    fun aServeOnTheJdksStackWhoseReceiveMemoryCannotBeMadeClosesItsSocket() = failsAndCloses(jdkStackOfThisRuntime())

    @Test
    fun aServeAnswersWhicheverBufferOfItsSetupIsRefused() = everyBufferRefusedInTurn(testNetStack)

    @Test
    fun aServeOnTheJdksStackAnswersWhicheverBufferOfItsSetupIsRefused() = everyBufferRefusedInTurn(jdkStackOfThisRuntime())

    @Test
    fun aConnectAnswersWhicheverBufferOfItsLoopIsRefused() = everyBufferOfALoopRefusedInTurn(testNetStack)

    @Test
    fun aConnectOnTheJdksStackAnswersWhicheverBufferOfItsLoopIsRefused() = everyBufferOfALoopRefusedInTurn(jdkStackOfThisRuntime())

    /** The factory refuses once the socket is bound: what the server makes after its bind. */
    private fun failsAndCloses(stack: NetStack): Unit =
        recordedBlocking {
            val factory = RefusingFactory(planted)
            val sockets = OpenedSockets()
            val served =
                served(stack, factory, sockets) {
                    factory.armed = true
                }
            assertIsPlanted(assertIs<QuicServe.Failed>(served).fault, "after the bind")
            assertEquals(1, sockets.all.size, "the server's socket was opened")
            sockets.assertAllClosedOnce("after the bind")
            assertEquals(0, factory.unfreed(), "no buffer is left held")
        }

    private fun everyBufferRefusedInTurn(stack: NetStack): Unit =
        recordedBlocking {
            var nth = 1
            var bound = 0
            while (true) {
                val factory = RunsOutAt(nth)
                val sockets = OpenedSockets()
                val served = served(stack, factory, sockets) {}
                if (served is QuicServe.Serving) {
                    (served.value as CoreListener<*>).closeAll()
                    break
                }
                assertIsPlanted(assertIs<QuicServe.Failed>(served, "buffer $nth").fault, "buffer $nth")
                assertEquals(0, factory.unfreed(), "buffer $nth was refused: no other is left held")
                if (sockets.all.isNotEmpty()) bound++
                sockets.assertAllClosedOnce("buffer $nth")
                nth++
            }
            assertTrue(bound > 0, "a buffer was refused after the bind too")
        }

    /** Every buffer a client's loop starts with, in turn, until the dial comes to its socket, which this engine refuses. */
    private fun everyBufferOfALoopRefusedInTurn(stack: NetStack): Unit =
        recordedBlocking {
            var nth = 1
            while (true) {
                val factory = RunsOutAt(nth)
                val real = stack.platformLinks()
                val engine =
                    object : DatagramEngine by real.engine {
                        override fun open(spec: LinkSpec): Opened = Opened.Refused(DatagramRefusal.Address.InUse)

                        override fun openWithoutWaiting(spec: LinkSpec): Opening = Opening.Settled(open(spec))
                    }
                val loops =
                    LoopSet(1, clock = realClock, stack = stack, links = { NativeLinks(engine, real.probe, real.watch, real.clients) })
                val connected =
                    answered {
                        connectCore(realClock, PORT, loops = loops, factory = factory)
                        throw AssertionError("a socket was opened")
                    }
                loops.stop().done.forEach { it.await() }
                assertEquals(0, factory.unfreed(), "buffer $nth: none is left held once the loop stopped")
                val end = assertIs<QuicConnectionEnd.Network.SocketFailed>(assertIs<QuicConnect.Failed>(connected, "buffer $nth").end)
                if (!factory.ranOut) break
                assertIsPlanted(end.fault, "buffer $nth")
                nth++
            }
            assertTrue(nth > 1, "a loop's memory was refused")
        }

    private fun assertIsPlanted(
        fault: QuicSocketFault,
        at: String,
    ) {
        val refused = assertIs<QuicSocketFault.OpenRefused>(fault, at)
        // A coroutine that rethrows it wraps it in a copy of itself: what the factory threw is at the end.
        val causes = generateSequence(assertIs<SocketMemoryFailed>(refused.thrown, at) as Throwable) { it.cause }
        assertSame<Throwable>(planted, causes.last(), at)
    }

    /**
     * A link whose [close] is counted: the question "is the socket of this serve closed" is put to the link the serve was given, never
     * to the system by binding the port again, since a port that was freed may be handed to anybody before the test asks.
     */
    private class CountedLink(
        private val real: DatagramLink,
    ) : DatagramLink by real {
        val closes = AtomicInteger()

        override fun close(): LinkClosed {
            closes.incrementAndGet()
            return real.close()
        }
    }

    /** The links an engine opened for one serve. */
    private class OpenedSockets {
        val all = CopyOnWriteArrayList<CountedLink>()

        fun assertAllClosedOnce(at: String) {
            all.forEachIndexed { i, link -> assertEquals(1, link.closes.get(), "$at: the serve closed its socket $i exactly once") }
        }
    }

    private suspend fun served(
        stack: NetStack,
        factory: BufferFactory,
        sockets: OpenedSockets,
        opened: () -> Unit,
    ): QuicServe<*> {
        val real = stack.platformLinks()
        val engine =
            object : DatagramEngine by real.engine {
                override fun open(spec: LinkSpec): Opened =
                    when (val made = real.engine.open(spec)) {
                        is Opened.Link -> {
                            val counted = CountedLink(made.link)
                            sockets.all += counted
                            opened()
                            Opened.Link(counted, made.paths, made.groups, made.local, made.granted)
                        }
                        is Opened.Refused -> made
                    }
            }
        return servedOrWhyNot {
            QuicServe.Serving(
                CoreListener(
                    coreServe(
                        mismatch = MismatchResponse.Fail,
                        bind = loopbackV4(),
                        tls = platformTlsConfig(),
                        options = coreTestOptions.forServer(),
                        factory = factory,
                        api = platformQuicheApi(),
                        readPolicy = Deadline.Within(10.seconds),
                        writePolicy = Deadline.Within(10.seconds),
                        stack = stack,
                        config = ServerConfig(clocks = realClock.clocks),
                        clock = realClock,
                        links = { NativeLinks(engine, real.probe, real.watch, real.clients) },
                    ),
                    Serves.Confirmed,
                ),
            )
        }
    }

    private companion object {
        /** Nothing is ever sent there: the engine refuses the socket. */
        const val PORT = 9
    }
}
