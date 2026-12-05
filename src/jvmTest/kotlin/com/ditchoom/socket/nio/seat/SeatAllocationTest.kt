@file:OptIn(com.ditchoom.socket.loop.InternalSocketLoopApi::class)

package com.ditchoom.socket.nio.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.socket.io.PendingWrite
import com.ditchoom.socket.loop.ChannelLoop
import java.lang.management.ManagementFactory
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The seat's steady state allocates nothing on the caller's thread: writes to a link that can take them leave inline
 * (one `write` each, or packed), over a real loopback connection whose peer drains on its own thread. The C1 lane runs
 * this again with C2 off (`jvmAllocationC1Test`), so a pass that only escape analysis earns shows as bytes there.
 */
class SeatAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private class Reused(
        size: Int,
    ) : PendingWrite() {
        override val buffer: PlatformBuffer = BufferFactory.Default.allocate(size)
        var done = 0

        override fun written() {
            done++
        }

        override fun failed(cause: Throwable) = throw cause
    }

    @Test
    fun inlineWritesOnASeatAllocateNothing() {
        val listener = ServerSocketChannel.open().bind(InetSocketAddress("127.0.0.1", 0))
        val client = SocketChannel.open(listener.localAddress)
        val peer = listener.accept()
        val drain =
            thread(name = "peer-drain", isDaemon = true) {
                val sink = ByteBuffer.allocateDirect(1 shl 16)
                while (peer.read(sink.clear()) >= 0) Unit
            }
        val loop = ChannelLoop("alloc-loop").also { it.start() }
        client.configureBlocking(false)
        val seat = TcpSeat(client, loop) { error("no reads here") }
        val write = Reused(64)
        val id = Thread.currentThread().threadId()
        val perRound =
            run {
                repeat(WARM_UP) { round(seat, write) }
                List(ROUNDS) {
                    val before = threads.getThreadAllocatedBytes(id)
                    round(seat, write)
                    threads.getThreadAllocatedBytes(id) - before
                }
            }
        seat.close()
        client.close()
        peer.close()
        listener.close()
        drain.join(10_000)
        assertEquals(0L, perRound.min(), "bytes per round of $WRITES_PER_ROUND inline writes: $perRound")
        assertEquals((WARM_UP + ROUNDS) * WRITES_PER_ROUND, write.done)
    }

    private fun round(
        seat: TcpSeat,
        write: Reused,
    ) {
        repeat(WRITES_PER_ROUND) {
            val target = write.done + 1
            write.buffer.position(0)
            write.buffer.setLimit(64)
            write.arm()
            seat.writer.submit(write)
            // A full send buffer parks the rest on the loop: wait for it, so the next arm finds the write done.
            while (write.done < target) Thread.onSpinWait()
        }
    }

    private companion object {
        const val WARM_UP = 200
        const val ROUNDS = 8
        const val WRITES_PER_ROUND = 1_024
    }
}
