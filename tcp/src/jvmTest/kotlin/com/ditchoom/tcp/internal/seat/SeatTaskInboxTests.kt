@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.LoopStopped
import com.ditchoom.io.loop.LoopTask
import java.net.InetSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A seat's reused task sits in its loop's inbox at most once, whoever asks for it and whenever: the inbox links the task itself,
 * so one pushed while it was queued cut every task queued after its first push out of the chain, and a caller waiting on one of
 * those waited for ever. The loop here is never started: the test runs its turns, so the order is the test's, with no thread and no wait.
 */
class SeatTaskInboxTests {
    private val listener = ServerSocketChannel.open().bind(InetSocketAddress("127.0.0.1", 0))
    private val client = SocketChannel.open(listener.localAddress).also { it.configureBlocking(false) }
    private val peer = listener.accept()

    @AfterTest
    fun closeAll() {
        client.close()
        peer.close()
        listener.close()
    }

    private class Counted : LoopTask() {
        var ran = 0

        override fun run(loop: ChannelLoop) {
            ran++
        }

        override fun gone(end: LoopStopped) = Unit
    }

    @Test
    fun aTaskAskedForTwiceWhileQueuedDoesNotCutOffTheTaskQueuedBeforeIt() {
        val loop = ChannelLoop("seat-task-inbox")
        val seat = TcpSeat(client, loop, chunks = CountingChunks())
        val before = Counted()
        loop.submit(before)
        seat.resumePush()
        seat.resumePush()
        val ran = loop.port.runWork()
        assertEquals(1, before.ran, "a task queued before the seat's was cut out of the inbox")
        assertEquals(2, ran, "the seat's task ran once however often it was asked for while it was queued")
    }

    @Test
    fun aTaskAskedForAgainOnceItRanIsQueuedAgain() {
        val loop = ChannelLoop("seat-task-rerun")
        val seat = TcpSeat(client, loop, chunks = CountingChunks())
        seat.resumePush()
        assertEquals(1, loop.port.runWork())
        seat.resumePush()
        assertEquals(1, loop.port.runWork(), "a request made after the run was dropped")
    }
}
