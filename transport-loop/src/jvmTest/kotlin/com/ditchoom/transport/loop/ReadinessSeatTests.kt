package com.ditchoom.transport.loop

import com.ditchoom.transport.loop.edge.ReadinessSeat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import java.nio.channels.DatagramChannel as NioChannel

/**
 * The seat's interleavings, each forced in order rather than hoped for: [ReadinessWait] stepped call by call, then a
 * real channel on a real [ChannelLoop].
 */
class ReadinessSeatTests {
    private class Wakes {
        val seen = mutableListOf<Pair<Int, Readiness>>()
        val side = ReadinessWait<Int> { waiter, readiness -> seen += waiter to readiness }
    }

    @Test
    fun aWaitAfterAnAbandonedOneReusesItsInterestAndArmsNothing() {
        val w = Wakes()
        assertEquals(Began.MustArm, w.side.begin(1))
        w.side.abandon(1)
        assertSame(WaitState.Abandoned, w.side.now)
        // The arm task from the first wait is still queued or ran: asking again would queue it twice.
        assertEquals(Began.Armed, w.side.begin(2))
        w.side.ready()
        assertEquals(listOf(2 to Readiness.Ready), w.seen)
        assertEquals(Began.MustArm, w.side.begin(3), "after a readiness the loop dropped interest: the next wait arms")
    }

    @Test
    fun theLoopFindingTheAbandonedSideFirstMakesTheNextWaitArm() {
        val w = Wakes()
        w.side.begin(1)
        w.side.abandon(1)
        // The loop sees readiness before the caller waits again: nobody to wake, interest dropped.
        w.side.ready()
        assertSame(WaitState.Idle, w.side.now)
        assertEquals(Began.MustArm, w.side.begin(2))
        assertEquals(emptyList(), w.seen)
    }

    @Test
    fun aLateGiveUpOfAWokenWaiterLeavesTheNextWaiterWaiting() {
        val w = Wakes()
        w.side.begin(1)
        w.side.ready()
        w.side.begin(2)
        // Waiter 1's timeout fires after it was woken: it must not abandon waiter 2's wait.
        w.side.abandon(1)
        assertIs<WaitState.Waiting<Int>>(w.side.now)
        w.side.ready()
        assertEquals(listOf(1 to Readiness.Ready, 2 to Readiness.Ready), w.seen)
    }

    @Test
    fun aCloseWakesTheWaiterOnceAndEveryLaterWaitIsRefused() {
        val w = Wakes()
        w.side.begin(1)
        w.side.shut()
        w.side.shut()
        w.side.ready()
        assertEquals(listOf(1 to Readiness.Closed), w.seen)
        assertEquals(Began.Shut, w.side.begin(2))
    }

    @Test
    fun aSecondWaiterIsRefusedBeforeItWaits() {
        val w = Wakes()
        w.side.begin(1)
        assertEquals(Began.Busy, w.side.begin(2))
        assertIs<WaitState.Waiting<Int>>(w.side.now)
    }

    @Test
    fun aReceiveWaitEndsWhenADatagramArrivesAndAgainAfterAGiveUp() =
        onASeat { seat, channel, peer ->
            val waiting = async { seat.awaitIncoming() }
            peer.send(ByteBuffer.wrap(byteArrayOf(1)), channel.localAddress)
            assertEquals(Readiness.Ready, withTimeout(5_000) { waiting.await() })
            channel.receive(ByteBuffer.allocate(8))
            // A wait that gives up leaves its interest armed; the next wait still sees the next datagram.
            assertNull(withTimeoutOrNull(50) { seat.awaitIncoming() })
            peer.send(ByteBuffer.wrap(byteArrayOf(2)), channel.localAddress)
            assertEquals(Readiness.Ready, withTimeout(5_000) { seat.awaitIncoming() })
        }

    @Test
    fun aCloseEndsTheWaitAndTheLoopLetsGoOfTheChannel() =
        onASeat { seat, channel, _ ->
            val waiting = async { seat.awaitIncoming() }
            while (!channel.isRegistered) Thread.onSpinWait()
            seat.close()
            channel.close()
            assertEquals(Readiness.Closed, withTimeout(5_000) { waiting.await() })
            assertEquals(Readiness.Closed, seat.awaitWritable())
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            // The key is cancelled on the loop and dropped by its next select, which closes the descriptor.
            while (channel.isRegistered && System.nanoTime() < deadline) Thread.onSpinWait()
            assertTrue(!channel.isRegistered, "the loop still holds the closed channel's key")
        }

    @Test
    fun aCloseBeforeTheArmRunsRegistersNothing() =
        onASeat { seat, channel, _ ->
            // The arm and the detach are queued in that order: the arm registers, the detach cancels.
            val waiting = async { seat.awaitIncoming() }
            seat.close()
            assertEquals(Readiness.Closed, withTimeout(5_000) { waiting.await() })
            channel.close()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (channel.isRegistered && System.nanoTime() < deadline) Thread.onSpinWait()
            assertTrue(!channel.isRegistered)
        }

    @Test
    fun aListenersIncomingWaitEndsWhenAConnectionIsQueued() {
        val loop = ChannelLoop("seat-accept").also { it.start() }
        val listener = ServerSocketChannel.open().bind(InetSocketAddress("127.0.0.1", 0)).also { it.configureBlocking(false) }
        val seat = ReadinessSeat(listener, loop) { error("the loop stopped: ${it.cause}") }
        try {
            runBlocking(Dispatchers.Default) {
                assertNull(listener.accept(), "nothing is queued yet")
                val waiting = async { seat.awaitIncoming() }
                SocketChannel.open(listener.localAddress).use { _ ->
                    assertEquals(Readiness.Ready, withTimeout(5_000) { waiting.await() })
                    listener.accept().use { accepted -> assertTrue(accepted != null) }
                }
            }
        } finally {
            seat.close()
            listener.close()
        }
    }

    @Test
    fun aLoopThatStopsEndsTheWaitAndSaysWhy() {
        val loop = ChannelLoop("seat-stop").also { it.start() }
        val channel = NioChannel.open().bind(InetSocketAddress("127.0.0.1", 0)).also { it.configureBlocking(false) }
        val failed = CompletableFuture<LoopStopped>()
        val seat = ReadinessSeat(channel, loop) { failed.complete(it) }
        runBlocking(Dispatchers.Default) {
            val waiting = async { seat.awaitIncoming() }
            while (!channel.isRegistered) Thread.onSpinWait()
            val boom = IllegalStateException("forced")
            loop.submit(
                object : LoopTask() {
                    override fun run(loop: ChannelLoop) = throw boom

                    override fun gone(end: LoopStopped) = Unit
                },
            )
            assertEquals(Readiness.Closed, withTimeout(5_000) { waiting.await() })
            assertSame(boom, failed.get(5, TimeUnit.SECONDS).cause)
        }
        channel.close()
    }

    private fun onASeat(block: suspend kotlinx.coroutines.CoroutineScope.(ReadinessSeat, NioChannel, NioChannel) -> Unit) {
        val loop = ChannelLoop("seat-test").also { it.start() }
        val channel = NioChannel.open().bind(InetSocketAddress("127.0.0.1", 0)).also { it.configureBlocking(false) }
        val peer = NioChannel.open().bind(InetSocketAddress("127.0.0.1", 0))
        val seat = ReadinessSeat(channel, loop) { error("the loop stopped: ${it.cause}") }
        try {
            runBlocking(Dispatchers.Default) { block(seat, channel, peer) }
        } finally {
            // A test that closed the seat closed the channel after it; the seat is closed once, as the channel does.
            if (channel.isOpen) seat.close()
            channel.close()
            peer.close()
        }
    }
}
