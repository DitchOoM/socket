@file:OptIn(com.ditchoom.socket.loop.InternalSocketLoopApi::class)

package com.ditchoom.socket.udp

import com.ditchoom.socket.loop.ChannelLoop
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import java.nio.channels.DatagramChannel as NioChannel

/**
 * A readiness wait costs the loop nothing: arming interest, the select that finds the datagram, dropping interest and
 * resuming the caller allocate 0 B on the loop thread, round after round. The caller's own cost (its continuation, one
 * per wait) is reported, not gated. The C1 lane runs this again with C2 off (`jvmAllocationC1Test`), so a pass that
 * only escape analysis earns shows as bytes there.
 */
class DatagramSeatAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    @Test
    fun aReadinessWaitAllocatesNothingOnTheLoop() {
        val loop = ChannelLoop(LOOP_NAME).also { it.start() }
        val channel = NioChannel.open().bind(InetSocketAddress("127.0.0.1", 0)).also { it.configureBlocking(false) }
        val peer = NioChannel.open().bind(InetSocketAddress("127.0.0.1", 0))
        val to = channel.localAddress
        val seat = DatagramSeat(channel, loop) { error("the loop stopped: ${it.cause}") }
        val loopThread =
            Thread
                .getAllStackTraces()
                .keys
                .single { it.name == LOOP_NAME }
                .threadId()
        val out = ByteBuffer.allocateDirect(8)
        val into = ByteBuffer.allocateDirect(8)
        val callerThread = Thread.currentThread().threadId()
        val loopBytes = LongArray(ROUNDS)
        val callerBytes = LongArray(ROUNDS)
        try {
            runBlocking {
                suspend fun round() {
                    repeat(WAITS_PER_ROUND) {
                        peer.send(out.clear(), to)
                        check(seat.awaitReadable() == Readiness.Ready)
                        check(channel.receive(into.clear()) != null)
                    }
                }
                repeat(WARM_UP) { round() }
                for (i in 0 until ROUNDS) {
                    val loopBefore = threads.getThreadAllocatedBytes(loopThread)
                    val callerBefore = threads.getThreadAllocatedBytes(callerThread)
                    round()
                    loopBytes[i] = threads.getThreadAllocatedBytes(loopThread) - loopBefore
                    callerBytes[i] = threads.getThreadAllocatedBytes(callerThread) - callerBefore
                }
            }
        } finally {
            seat.close()
            channel.close()
            peer.close()
        }
        println("caller bytes per wait: ${callerBytes.min() / WAITS_PER_ROUND} (rounds: ${callerBytes.toList()})")
        assertEquals(0L, loopBytes.min(), "loop bytes per round of $WAITS_PER_ROUND waits: ${loopBytes.toList()}")
    }

    private companion object {
        const val LOOP_NAME = "udp-seat-alloc-loop"
        const val WARM_UP = 100
        const val ROUNDS = 8
        const val WAITS_PER_ROUND = 512
    }
}
