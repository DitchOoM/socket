package com.ditchoom.quic.quiche.core.ready

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.PollerAnswer
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.WakeCause
import com.ditchoom.io.loop.WriteInterest
import com.ditchoom.quic.quiche.NativeSocketRefusal
import com.ditchoom.quic.quiche.NetBinding
import com.ditchoom.quic.quiche.SocketRefusal
import com.ditchoom.quic.quiche.core.edge.specOf
import com.ditchoom.quic.quiche.core.testing.assumeNativeStack
import com.ditchoom.quic.quiche.core.testing.nativeShim
import com.ditchoom.quic.quiche.core.testing.nativeStack
import com.ditchoom.quic.quiche.core.time.MonotonicClock
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.core.udp.SocketPeer
import com.ditchoom.quic.quiche.core.udp.toPeerKey
import com.ditchoom.quic.quiche.link.ClientSockets
import com.ditchoom.quic.quiche.link.nativeLinks
import com.ditchoom.quic.quiche.toPeerKey
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.Opened
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.util.function.IntSupplier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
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
        val client = link(SocketPeer.Connected(server.local))
        try {
            assertSame(PollerAnswer.Taken, poller.add(SocketRef(IntSupplier { descriptorOf(server) }), 3))
            assertSame(PollerAnswer.Taken, poller.add(SocketRef(IntSupplier { descriptorOf(client) }), 9))
            assertSame(PollerAnswer.Taken, poller.interest(9, WriteInterest.Wanted))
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
            assertSame(PollerAnswer.Taken, poller.interest(9, WriteInterest.None))
            poller.remove(3)
            poller.remove(9)
        } finally {
            client.link.close()
            server.link.close()
            poller.close()
        }
    }

    /** A descriptor closed before the poller had it: that socket is refused, and the poller goes on. */
    @Test
    fun aDescriptorThatIsClosedIsRefusedAndTheOthersAreWatched() {
        val poller = open()
        val other = link(SocketPeer.Unconnected)
        try {
            val refused = assertIs<PollerAnswer.Refused>(poller.add(SocketRef(IntSupplier { NUMBER }), 3))
            assertEquals(SocketRefusal.EBadF, assertIs<NativeSocketRefusal>(refused.failure).refusal)
            assertSame(PollerAnswer.Taken, poller.interest(3, WriteInterest.Wanted), "a token that was refused is not watched")
            poller.remove(3)
            assertSame(PollerAnswer.Taken, poller.add(SocketRef(IntSupplier { descriptorOf(other) }), 3))
            assertSame(PollerAnswer.Taken, poller.interest(3, WriteInterest.Wanted))
            assertEquals(WakeCause.Writable, poller.await(NextDue.None, ReadyTokens(8), MonotonicClock.now()))
        } finally {
            other.link.close()
            poller.close()
        }
    }

    /**
     * A socket closed under the poller frees its descriptor's number, which the next socket of the loop may get. What is still asked of the
     * first one's token never reaches that socket.
     */
    @Test
    fun aDescriptorNumberThatChangedHandsBelongsToTheTokenAddedLast() {
        assumeNativeStack()
        val taken = ArrayList<Int>()
        val changed = ArrayList<Pair<Int, Int>>()
        val kernel =
            object : com.ditchoom.quic.quiche.NetShim by shim {
                override fun pollerAdd(
                    poller: Long,
                    fd: Int,
                    token: Int,
                ): Int = 0

                override fun pollerModify(
                    poller: Long,
                    fd: Int,
                    token: Int,
                    watch: Int,
                ): Int = 0.also { changed += fd to token }

                override fun pollerRemove(
                    poller: Long,
                    fd: Int,
                ): Int = 0.also { taken += fd }
            }
        val poller = assertIs<PollerOpened.Opened>(NativePoller.open(kernel, 16)).poller
        assertSame(PollerAnswer.Taken, poller.add(SocketRef(IntSupplier { NUMBER }), 3))
        assertSame(PollerAnswer.Taken, poller.add(SocketRef(IntSupplier { NUMBER }), 9))
        assertIs<PollerAnswer.Refused>(poller.interest(3, WriteInterest.Wanted))
        assertEquals(emptyList(), changed, "the first socket's interest was set on the second")
        poller.remove(3)
        assertEquals(emptyList(), taken, "the second socket was taken off with the first one's token")
        assertSame(PollerAnswer.Taken, poller.interest(9, WriteInterest.Wanted))
        poller.remove(9)
        assertEquals(listOf(NUMBER to 9), changed)
        assertEquals(listOf(NUMBER), taken)
        poller.close()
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
            nativeLinks(nativeStack(NativePollerTests::class)).engine.open(
                specOf(
                    InetSocketAddress("127.0.0.1", 0).toPeerKey(),
                    peer,
                    SocketBuffers.Default,
                    ClientSockets.ConnectedToPeer,
                    NetworkBinding.DefaultRoute,
                ),
            ),
        )

    private fun descriptorOf(opened: Opened.Link): Int = assertIs<LinkWaits.Readiness>(opened.link.waits).fd

    private companion object {
        /** A descriptor no process has. */
        const val NUMBER = 60_000
    }
}
