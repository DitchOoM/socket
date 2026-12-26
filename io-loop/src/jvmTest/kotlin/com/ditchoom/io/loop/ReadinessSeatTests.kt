package com.ditchoom.io.loop

import com.ditchoom.io.loop.edge.ReadinessSeat
import kotlinx.coroutines.CoroutineStart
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
        assertSame(WaitState.Armed, w.side.now)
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
    fun aWaitAfterAnArrivalReusesItsInterestUntilAnArrivalNobodyWaitsFor() {
        val w = Wakes()
        assertEquals(Began.MustArm, w.side.begin(1))
        assertEquals(Interest.Stays, w.side.arrived())
        assertEquals(Began.Armed, w.side.begin(2), "the interest stayed")
        assertEquals(Interest.Stays, w.side.arrived())
        assertEquals(Interest.Drop, w.side.arrived(), "nobody waits: the next arrivals must not wake the loop")
        assertEquals(Interest.Drop, w.side.arrived())
        assertEquals(Began.MustArm, w.side.begin(3))
        assertEquals(listOf(1 to Readiness.Ready, 2 to Readiness.Ready), w.seen)
    }

    @Test
    fun aRefusedWaitIsToldAndTheNextOneAsksAgain() {
        val w = Wakes()
        w.side.begin(1)
        w.side.refused()
        assertEquals(listOf(1 to Readiness.Refused), w.seen)
        assertEquals(Began.MustArm, w.side.begin(2))
        w.side.abandon(2)
        w.side.refused()
        assertEquals(Began.MustArm, w.side.begin(3), "a wait given up holds no interest the system refused")
    }

    /** A stopped loop hands a seat's tasks back on every thread that brings one: the second of them arrives inside the first's callback here. */
    @Test
    fun aStoppedLoopLetsGoOfASeatOnce() {
        val end = LoopStopped(IllegalStateException("the loop died"))
        val loop = ChannelLoop("never started")
        var told = 0
        lateinit var seat: ReadinessSeat
        seat =
            ReadinessSeat(SocketRef.NotPolled, Ops.READ, loop, offTheLoop = {
                told++
                if (told == 1) seat.loopStopped(end)
            }) { }
        seat.loopStopped(end)
        assertEquals(1, told, "whoever is told closes the descriptor's last hold")
        loop.discard()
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
        onASeat { seat, channel, peer, _ ->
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
        onASeat { seat, channel, _, loop ->
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { seat.awaitIncoming() }
            loop.settle()
            assertTrue(channel.isRegistered, "the arm ran before the settle")
            seat.close()
            channel.close()
            seat.channelClosed()
            assertEquals(Readiness.Closed, withTimeout(5_000) { waiting.await() })
            assertEquals(Readiness.Closed, seat.awaitWritable())
            // The detach and the sweep were queued before this: the select after them has dropped the key by the time it returns.
            loop.settle()
            assertTrue(!channel.isRegistered, "the loop still holds the closed channel's key")
        }

    @Test
    fun aCloseBeforeTheArmRunsRegistersNothing() =
        onASeat { seat, channel, _, loop ->
            // The arm and the detach are queued in that order: the arm registers, the detach cancels.
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { seat.awaitIncoming() }
            seat.close()
            assertEquals(Readiness.Closed, withTimeout(5_000) { waiting.await() })
            channel.close()
            seat.channelClosed()
            loop.settle()
            assertTrue(!channel.isRegistered)
        }

    /**
     * The JDK drops a cancelled key at the next select and does not wake one in progress: a key a closing thread cancels
     * as the loop's select begins to block stays registered, holding the descriptor, until something else wakes the loop.
     * So the one who closed the channel says so, and the sleeping loop is woken to select.
     */
    @Test
    fun aSeatToldItsChannelClosedWakesTheSleepingLoop() =
        onASeat { seat, channel, _, loop ->
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { seat.awaitIncoming() }
            loop.settle()
            while (!loop.port.asleep) Thread.onSpinWait()
            val wakesBefore = loop.wakes
            seat.channelClosed()
            assertEquals(1, loop.wakes - wakesBefore, "the sleeping loop was woken to sweep the closed channel's key")
            seat.close()
            channel.close()
            waiting.await()
        }

    /** A close from any thread, the channel closed right after it: the key is gone every time, not most. */
    @Test
    fun aCloseRacingTheChannelsCloseNeverLeavesTheKey() {
        val loop = ChannelLoop("seat-close-race").also { it.start() }
        repeat(CLOSE_RACES) {
            val channel = NioChannel.open().bind(InetSocketAddress("127.0.0.1", 0)).also { it.configureBlocking(false) }
            val seat = ReadinessSeat(channel, loop) { error("the loop stopped: ${it.cause}") }
            runBlocking(Dispatchers.Default) {
                val waiting = async(start = CoroutineStart.UNDISPATCHED) { seat.awaitIncoming() }
                seat.close()
                channel.close()
                seat.channelClosed()
                assertEquals(Readiness.Closed, withTimeout(5_000) { waiting.await() })
                loop.settle()
                assertTrue(!channel.isRegistered, "race $it: the loop still holds the closed channel's key")
            }
        }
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
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { seat.awaitIncoming() }
            loop.settle()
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

    /**
     * Returns once the loop has run every task queued before this call and then selected: a second call, once the first
     * returned, is a pass whose select began after the first pass's select ended.
     */
    private fun ChannelLoop.settle() {
        repeat(2) {
            val ran = CompletableFuture<Unit>()
            submit(
                object : LoopTask() {
                    override fun run(loop: ChannelLoop) {
                        ran.complete(Unit)
                    }

                    override fun gone(end: LoopStopped) {
                        ran.complete(Unit)
                    }
                },
            )
            ran.get(5, TimeUnit.SECONDS)
        }
    }

    /**
     * The channel closes in the very pass that hears of it, so its port is held until the select after that pass. The port is asked for
     * on the loop, where only that select can have freed it: a word given in the same pass finds it taken.
     */
    @Test
    fun aClosedChannelsPortIsFreeWhenTheLoopSaysSo() =
        onASeat { seat, channel, _, loop ->
            val at = channel.localAddress
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { seat.awaitIncoming() }
            val rebound = CompletableFuture<Unit>()
            val submitted = CompletableFuture<Unit>()
            val held = CompletableFuture<Boolean>()
            // Holds the loop, after the wait's own task, until the two below are queued: one pass takes both.
            loop.submit(
                onTheLoop {
                    held.complete(channel.isRegistered)
                    submitted.get(5, TimeUnit.SECONDS)
                },
            )
            assertTrue(held.get(5, TimeUnit.SECONDS), "the loop's selector watches the channel")
            loop.submit(onTheLoop { channel.close() })
            seat.channelClosed {
                val bound = runCatching { NioChannel.open().use { it.bind(at) } }
                bound.fold({ rebound.complete(Unit) }, { rebound.completeExceptionally(it) })
            }
            submitted.complete(Unit)
            rebound.get(5, TimeUnit.SECONDS)
            seat.close()
            assertSame(Readiness.Closed, waiting.await())
        }

    private fun onTheLoop(work: () -> Unit) =
        object : LoopTask() {
            override fun run(loop: ChannelLoop) = work()

            override fun gone(end: LoopStopped) = error("the loop stopped: ${end.cause}")
        }

    private fun onASeat(block: suspend kotlinx.coroutines.CoroutineScope.(ReadinessSeat, NioChannel, NioChannel, ChannelLoop) -> Unit) {
        val loop = ChannelLoop("seat-test").also { it.start() }
        val channel = NioChannel.open().bind(InetSocketAddress("127.0.0.1", 0)).also { it.configureBlocking(false) }
        val peer = NioChannel.open().bind(InetSocketAddress("127.0.0.1", 0))
        val seat = ReadinessSeat(channel, loop) { error("the loop stopped: ${it.cause}") }
        try {
            runBlocking(Dispatchers.Default) { block(seat, channel, peer, loop) }
        } finally {
            // A test that closed the seat closed the channel after it; the seat is closed once, as the channel does.
            if (channel.isOpen) seat.close()
            channel.close()
            peer.close()
        }
    }

    private companion object {
        const val CLOSE_RACES = 300
    }
}
