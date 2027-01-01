@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.leakkit.leaked
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.internal.nio.util.shutdownOutputNow
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Ending our direction of a seated connection runs the JDK's `shutdownOutput` on the seat's loop thread. The JDK holds the channel's
 * state lock across that native call, and a read on the loop takes the same lock: run on a caller's thread that is descheduled inside
 * it, it held up every connection of the loop (nightly of alpha21, "io-loop-1" blocked on a worker in `shutdownOutput`).
 */
class SeatCloseWriteOnLoopTests {
    private val listener = ServerSocketChannel.open().bind(InetSocketAddress("127.0.0.1", 0))
    private val client = SocketChannel.open(listener.localAddress)
    private val peer = listener.accept()

    @AfterTest
    fun closeAll() {
        client.close()
        peer.close()
        listener.close()
    }

    private class Probe(
        channel: SocketChannel,
    ) : SeatTcpConnection(TcpConfig.client(TransportConfig.Default.leaked())) {
        /** The thread that ran the shutdown, and whether it was the seat's loop thread. */
        @Volatile var ranOn: Thread? = null

        @Volatile var onLoop = false

        init {
            channel.configureBlocking(false)
            seated(TcpSeat(channel, TcpSeat.loops.next { throw it }, chunks = CountingChunks()))
        }

        override fun endOutputOnLoop() {
            ranOn = Thread.currentThread()
            onLoop = seat.onLoopThread()
            socket.shutdownOutputNow()
        }
    }

    @Test
    fun theShutdownOfOurDirectionRunsOnTheLoopThreadAndTheFinStillArrives(): Unit =
        runBlocking(Dispatchers.Default) {
            val socket = Probe(client)
            withTimeout(10_000) { socket.closeWrite() }
            assertTrue(socket.onLoop, "shutdownOutput ran on ${socket.ranOn}, not on the seat's loop thread")
            // The peer reads the end of the stream: the FIN went out.
            peer.configureBlocking(true)
            assertEquals(-1, peer.read(ByteBuffer.allocate(1)))
        }
}
