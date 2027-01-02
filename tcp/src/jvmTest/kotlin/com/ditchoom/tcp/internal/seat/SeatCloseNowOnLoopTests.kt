@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import java.net.InetSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.CountDownLatch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * An open that fails or loses ([closeNow]) ends a connected channel that its loop watches. The JDK holds that channel's state lock across
 * the native calls of such a close (the shutdown of its output among them), and a read on the loop takes the same lock: run on the
 * caller's thread, a close that is descheduled inside it held up every connection of the loop (the same fault as `shutdownOutput`).
 */
class SeatCloseNowOnLoopTests {
    private val listener = ServerSocketChannel.open().bind(InetSocketAddress("127.0.0.1", 0))
    private val client = SocketChannel.open(listener.localAddress)
    private val peer = listener.accept()

    @AfterTest
    fun closeAll() {
        client.close()
        peer.close()
        listener.close()
    }

    /** The seat's channel as it is, but for the thread its close ran on. */
    private class Recording(
        channel: SocketChannel,
    ) : NioSeatChannel(channel) {
        val closedOn = arrayOfNulls<Thread>(1)
        val done = CountDownLatch(1)

        override fun closeNow() {
            closedOn[0] = Thread.currentThread()
            super.closeNow()
            done.countDown()
        }
    }

    @Test
    fun theChannelIsClosedOnTheLoopThreadAndNotOnTheCallers() {
        client.configureBlocking(false)
        val recording = Recording(client)
        val loop = TcpSeat.loops.next { throw it }
        val seat = TcpSeat(recording, loop, chunks = CountingChunks())

        // The forced order: the loop is busy with a task of its own when the caller closes, so what the caller's thread itself did is
        // all there is to see when the call returns.
        val busy = CountDownLatch(1)
        val running = CountDownLatch(1)
        seat.runOnLoop {
            running.countDown()
            busy.await()
        }
        running.await()

        seat.closeNow()

        assertEquals(null, recording.closedOn[0], "the caller's thread did not close the channel")
        assertTrue(client.isOpen, "the channel is still open: the loop closes it")

        busy.countDown()
        recording.done.await()
        val closer = assertNotNull(recording.closedOn[0])
        assertTrue(closer !== Thread.currentThread(), "closed on ${closer.name}, the caller's thread")
        assertTrue(!client.isOpen)
        // The peer reads the end of the stream: the close still puts the FIN out.
        peer.configureBlocking(true)
        assertEquals(-1, peer.read(java.nio.ByteBuffer.allocate(1)))
    }
}
