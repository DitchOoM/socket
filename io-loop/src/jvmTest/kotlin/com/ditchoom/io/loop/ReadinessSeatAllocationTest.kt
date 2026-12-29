package com.ditchoom.io.loop

import com.ditchoom.io.loop.edge.ReadinessSeat
import com.ditchoom.testshared.AllocationWindows
import kotlinx.coroutines.runBlocking
import java.nio.ByteBuffer
import java.nio.channels.Pipe
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A readiness wait costs the loop nothing: arming interest, the select that finds the bytes, dropping interest and
 * resuming the caller allocate 0 B on the loop thread, round after round. The caller's own cost (its continuation, one
 * per wait) is reported, not gated. The C1 lane runs this again with C2 off (`:io-loop:jvmAllocationC1Test`), so a pass that
 * only escape analysis earns shows as bytes there.
 */
class ReadinessSeatAllocationTest {
    @Test
    fun aReadinessWaitAllocatesNothingOnTheLoop() {
        val loop = ChannelLoop(LOOP_NAME).also { it.start() }
        // A pipe, not UDP: the wait has no bound, and macOS loses a datagram on loopback now and then.
        val pipe = Pipe.open()
        val channel = pipe.source().also { it.configureBlocking(false) }
        val peer = pipe.sink()
        val seat = ReadinessSeat(channel, loop) { error("the loop stopped: ${it.cause}") }
        val loopThread =
            Thread
                .getAllStackTraces()
                .keys
                .single { it.name == LOOP_NAME }
                .id
        val out = ByteBuffer.allocateDirect(8)
        val into = ByteBuffer.allocateDirect(8)
        val callerThread = Thread.currentThread().id
        val loopBytes = LongArray(ROUNDS)
        val callerBytes = LongArray(ROUNDS)
        try {
            runBlocking {
                suspend fun round() {
                    repeat(WAITS_PER_ROUND) {
                        check(peer.write(out.clear()) == into.capacity())
                        check(seat.awaitIncoming() == Readiness.Ready)
                        check(channel.read(into.clear()) == into.capacity())
                    }
                }
                repeat(WARM_UP) { round() }
                val rounds = AllocationWindows.roundsOn(longArrayOf(loopThread, callerThread), ROUNDS) { round() }
                rounds.all(0).forEachIndexed { i, b -> loopBytes[i] = b }
                rounds.all(1).forEachIndexed { i, b -> callerBytes[i] = b }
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
        const val LOOP_NAME = "seat-alloc-loop"
        const val WARM_UP = 100
        const val ROUNDS = 8
        const val WAITS_PER_ROUND = 512
    }
}
