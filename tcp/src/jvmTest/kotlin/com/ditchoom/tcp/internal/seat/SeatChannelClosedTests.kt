@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.LoopStopped
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A channel closed on a thread other than its loop's, after the seat's own close asked the loop to cancel the key, can leave
 * the key registered: `AbstractSelectionKey.cancel` marks the key invalid before it queues it, so the loop's cancel, run between
 * the two steps of the closing thread's, queues nothing, and the loop then sleeps in its select with the key and the descriptor
 * held. The closer therefore tells the seat once its close returned, and the seat puts a task on the loop, whose pass selects.
 * The loop here is never started: the test runs its turns, so the order is the test's, with no thread and no wait.
 */
class SeatChannelClosedTests {
    private val listener = ServerSocketChannel.open().bind(InetSocketAddress("127.0.0.1", 0))
    private val client = SocketChannel.open(listener.localAddress).also { it.configureBlocking(false) }
    private val peer = listener.accept()

    @AfterTest
    fun closeAll() {
        client.close()
        peer.close()
        listener.close()
    }

    @Test
    fun aSeatToldItsChannelClosedPutsASweepOnItsLoop() {
        val loop = ChannelLoop("seat-channel-closed")
        val seat = TcpSeat(client, loop, chunks = CountingChunks())
        seat.close()
        client.close()
        seat.channelClosed()
        assertEquals(2, loop.port.runWork(), "the detach and the sweep that makes the loop select once the channel is closed")
    }

    @Test
    fun aSweepAskedForTwiceWhileQueuedRunsOnce() {
        val loop = ChannelLoop("seat-channel-closed-once")
        val seat = TcpSeat(client, loop, chunks = CountingChunks())
        seat.channelClosed()
        seat.channelClosed()
        assertEquals(1, loop.port.runWork())
    }

    @Test
    fun aSweepAskedForOnceItRanIsQueuedAgain() {
        val loop = ChannelLoop("seat-channel-closed-again")
        val seat = TcpSeat(client, loop, chunks = CountingChunks())
        seat.channelClosed()
        assertEquals(1, loop.port.runWork())
        seat.channelClosed()
        assertEquals(1, loop.port.runWork())
    }

    @Test
    fun theLinkTheSeatClosesAfterAGiveUpTellsTheLoop() {
        val loop = ChannelLoop("seat-channel-closed-link")
        val seat = TcpSeat(client, loop, chunks = CountingChunks())
        seat.close()
        seat.closeChannelFromCaller()
        assertEquals(2, loop.port.runWork(), "the detach, then the sweep after the channel's close")
        assertEquals(false, client.isOpen)
    }

    @Test
    fun aGoodbyeAskedForOfALoopThatStoppedIsTold() {
        val loop = ChannelLoop("seat-goodbye-late")
        val seat = TcpSeat(client, loop, chunks = CountingChunks())
        loop.port.stop(LoopStopped(IOException("the loop stopped")))
        var told = 0
        seat.finish { told++ }
        assertEquals(1, told, "whoever closed the connection waits for this word")
        assertEquals(false, client.isOpen)
    }

    @Test
    fun aGoodbyeStillQueuedWhenItsLoopStopsIsTold() {
        val loop = ChannelLoop("seat-goodbye-queued")
        val seat = TcpSeat(client, loop, chunks = CountingChunks())
        var told = 0
        seat.finish { told++ }
        assertEquals(0, told)
        loop.port.stop(LoopStopped(IOException("the loop stopped")))
        assertEquals(1, told, "whoever closed the connection waits for this word")
        assertEquals(false, client.isOpen)
    }
}
