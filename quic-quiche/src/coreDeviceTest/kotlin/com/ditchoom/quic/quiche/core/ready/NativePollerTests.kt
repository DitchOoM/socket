package com.ditchoom.quic.quiche.core.ready

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.WakeCause
import com.ditchoom.io.loop.WriteInterest
import com.ditchoom.quic.quiche.NetBinding
import com.ditchoom.quic.quiche.core.edge.specOf
import com.ditchoom.quic.quiche.core.testing.assumeNativeStack
import com.ditchoom.quic.quiche.core.testing.nativeShim
import com.ditchoom.quic.quiche.core.time.MonotonicClock
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.core.udp.SocketPeer
import com.ditchoom.quic.quiche.core.udp.toPathKey
import com.ditchoom.quic.quiche.link.ClientSockets
import com.ditchoom.quic.quiche.link.nativeLinks
import com.ditchoom.quic.quiche.toPathKey
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.Opened
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.util.function.IntSupplier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The native poller against the kernel: it wakes when woken, times out no earlier than asked, and reports a socket. */
@OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)
class NativePollerTests {
    private val shim by lazy { nativeShim(NativePollerTests::class) }

    @Test
    fun theBindingIsTheOneThisRuntimeLoadsQuicheThrough() {
        val expected = if (System.getProperty("quiche.expectedJvmBackend") == "ffm") NetBinding.Ffm else NetBinding.Jni
        assertEquals(expected, shim.binding)
    }

    @Test
    fun aPollerAtATaggedAddressIsOpenedAndOnlyASmallNegatedCodeIsARefusal() {
        // Android tags the top byte of heap pointers: as a signed number the address is negative.
        val tagged =
            object : com.ditchoom.quic.quiche.NetShim by shim {
                override fun pollerOpen(capacity: Int): Long = -0x4BFF_FF8E_DCBA_9880L
            }
        assertIs<PollerOpened.Opened>(NativePoller.open(tagged, 16))
        val refused =
            object : com.ditchoom.quic.quiche.NetShim by shim {
                override fun pollerOpen(capacity: Int): Long = -13L
            }
        assertEquals(
            com.ditchoom.quic.quiche.SocketRefusal.ENoMem,
            assertIs<PollerOpened.Refused>(NativePoller.open(refused, 16)).refusal,
        )
    }

    @Test
    fun aWakeEndsAWaitThatHasNoDeadline() {
        val poller = open()
        val ready = ReadyTokens(8)
        Thread { poller.wake() }.start()
        assertEquals(WakeCause.Woken, poller.await(NextDue.None, ready, MonotonicClock.now()))
        poller.close()
    }

    @Test
    fun aTimedWaitEndsAtItsDeadlineAndNotBefore() {
        val poller = open()
        val start = MonotonicClock.now().value
        assertEquals(WakeCause.Deadline, poller.await(NextDue.at(start + 20_000_000L), ReadyTokens(8), MonotonicClock.now()))
        assertTrue(MonotonicClock.now().value - start >= 20_000_000L, "woke early")
        poller.close()
    }

    @Test
    fun aDatagramMakesItsSocketsTokenReadyAndWriteInterestReportsWritable() {
        val poller = open()
        val server = link(SocketPeer.Unconnected)
        val client = link(SocketPeer.Connected(server.local.toPathKey()))
        try {
            poller.add(SocketRef(IntSupplier { descriptorOf(server) }), 3)
            poller.add(SocketRef(IntSupplier { descriptorOf(client) }), 9)
            poller.interest(9, WriteInterest.Wanted)
            DatagramChannel.open().use { sender ->
                sender.send(ByteBuffer.wrap(ByteArray(100)), InetSocketAddress("127.0.0.1", server.local.port))
            }
            val ready = ReadyTokens(8)
            val seen = HashSet<Int>()
            val until = System.nanoTime() + 5_000_000_000L
            while (!(3 in seen && 9 in seen) && System.nanoTime() < until) {
                val now = MonotonicClock.now()
                poller.await(NextDue.at(now.value + 100_000_000L), ready, now)
                for (i in 0 until ready.count) seen.add(ready.tokenAt(i))
            }
            assertEquals(setOf(3, 9), seen)
            poller.interest(9, WriteInterest.None)
            poller.remove(3)
            poller.remove(9)
        } finally {
            client.link.close()
            server.link.close()
            poller.close()
        }
    }

    @Test
    fun aSecondCloseNeverReachesNativeCodeAndNorDoesAWakeAfterTheClose() {
        assumeNativeStack()
        var closes = 0
        var wakes = 0
        val counting =
            object : com.ditchoom.quic.quiche.NetShim by shim {
                override fun pollerClose(poller: Long) {
                    closes++
                    shim.pollerClose(poller)
                }

                override fun pollerWake(poller: Long): Int {
                    wakes++
                    return shim.pollerWake(poller)
                }
            }
        val poller = assertIs<PollerOpened.Opened>(NativePoller.open(counting, 16)).poller
        poller.wake()
        poller.close()
        poller.close()
        poller.wake()
        assertEquals(1, closes, "the native poller is freed once")
        assertEquals(1, wakes, "a wake after the close never reaches the freed poller")
    }

    @Test
    fun wakesRacingACloseFreeThePollerExactlyOnceAndNeverAfterItIsFreed() {
        assumeNativeStack()
        repeat(200) {
            val freed =
                java.util.concurrent.atomic
                    .AtomicInteger()
            val afterFree =
                java.util.concurrent.atomic
                    .AtomicInteger()
            val counting =
                object : com.ditchoom.quic.quiche.NetShim by shim {
                    override fun pollerClose(poller: Long) {
                        freed.incrementAndGet()
                        shim.pollerClose(poller)
                    }

                    override fun pollerWake(poller: Long): Int {
                        if (freed.get() != 0) afterFree.incrementAndGet()
                        return shim.pollerWake(poller)
                    }
                }
            val poller = assertIs<PollerOpened.Opened>(NativePoller.open(counting, 16)).poller
            val start = java.util.concurrent.CountDownLatch(1)
            val wakers =
                List(3) {
                    Thread {
                        start.await()
                        repeat(50) { poller.wake() }
                    }.also(Thread::start)
                }
            start.countDown()
            poller.close()
            wakers.forEach(Thread::join)
            assertEquals(1, freed.get())
            assertEquals(0, afterFree.get())
        }
    }

    private fun open(): NativePoller {
        assumeNativeStack()
        return assertIs<PollerOpened.Opened>(NativePoller.open(shim, 16)).poller
    }

    /** A socket of the platform's engine on loopback, which the poller watches by its descriptor. */
    private fun link(peer: SocketPeer): Opened.Link =
        assertIs<Opened.Link>(
            nativeLinks().engine.open(
                specOf(InetSocketAddress("127.0.0.1", 0).toPathKey(), peer, SocketBuffers.Default, ClientSockets.ConnectedToPeer),
            ),
        )

    private fun descriptorOf(opened: Opened.Link): Int = assertIs<LinkWaits.Readiness>(opened.link.waits).fd
}
