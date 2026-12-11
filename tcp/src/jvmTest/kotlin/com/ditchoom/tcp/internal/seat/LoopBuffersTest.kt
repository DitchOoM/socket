package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import java.lang.management.ManagementFactory
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/**
 * A loop's buffers: taken and given back on the owner thread for 0 B once warm (gated under C2 here and again with C2
 * off on the C1 lane), and every misuse refused before the pool sees the buffer, so no buffer is ever cached twice.
 */
class LoopBuffersTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private fun buffers(max: Int = LoopBuffers.DEFAULT_MAX_OUT) = LoopBuffers(ThreadMark.ofCurrent(), BufferFactory.Default, CHUNK, max)

    @Test
    fun aTakeAndGiveBackAllocateNothingOnceWarm() {
        val loop = buffers()
        val id = Thread.currentThread().threadId()

        fun round() =
            repeat(TAKES) {
                val a = loop.take()
                val b = loop.take()
                loop.giveBack(a)
                loop.giveBack(b)
            }
        repeat(WARM_UP) { round() }
        val perRound =
            List(ROUNDS) {
                val before = threads.getThreadAllocatedBytes(id)
                round()
                threads.getThreadAllocatedBytes(id) - before
            }
        // The least of the rounds: a C2 compile request's string can land in one (jit-compile-request-charges-alloc-gates).
        assertEquals(0L, perRound.min(), "bytes per $TAKES take/give-back pairs of two: $perRound")
        assertEquals(0, loop.outstanding)
    }

    @Test
    fun aGivenBackBufferIsTheNextTake() {
        val loop = buffers()
        val a = loop.take()
        loop.giveBack(a)
        assertSame(a, loop.take())
    }

    @Test
    fun aSecondGiveBackIsRefusedAndThePoolHoldsTheBufferOnce() {
        val loop = buffers()
        val a = loop.take()
        loop.giveBack(a)
        assertFailsWith<LoopBufferMisuse.NotLent> { loop.giveBack(a) }
        // Cached once: two takes get two buffers.
        val first = loop.take()
        val second = loop.take()
        assertSame(a, first)
        check(first !== second) { "the pool handed the same buffer out twice" }
    }

    @Test
    fun aSecondGiveBackAfterAnotherTakeIsRefusedWhileThatTakeHoldsIt() {
        val loop = buffers()
        val a = loop.take()
        loop.giveBack(a)
        val again = loop.take()
        assertSame(a, again)
        loop.giveBack(again)
        assertFailsWith<LoopBufferMisuse.NotLent> { loop.giveBack(a) }
    }

    @Test
    fun anotherPoolsBufferIsRefused() {
        val loop = buffers()
        val foreign = BufferFactory.Default.allocate(CHUNK.bytes)
        assertFailsWith<LoopBufferMisuse.NotLent> { loop.giveBack(foreign) }
    }

    @Test
    fun aGiveBackOffTheOwnerThreadIsRefused() {
        val loop = buffers()
        val a = loop.take()
        var thrown: Throwable? = null
        thread(name = "not-the-loop") { thrown = runCatching { loop.giveBack(a) }.exceptionOrNull() }.join()
        check(thrown is LoopBufferMisuse.WrongThread) { "expected WrongThread, got $thrown" }
        // Still out, so its holder gives it back on the loop.
        assertEquals(1, loop.outstanding)
        loop.giveBack(a)
        assertEquals(0, loop.outstanding)
    }

    @Test
    fun aTakeOffTheOwnerThreadIsRefused() {
        val loop = buffers()
        var thrown: Throwable? = null
        thread(name = "not-the-loop") { thrown = runCatching { loop.take() }.exceptionOrNull() }.join()
        check(thrown is LoopBufferMisuse.WrongThread) { "expected WrongThread, got $thrown" }
        assertEquals(0, loop.outstanding)
    }

    @Test
    fun moreOutThanTrackedIsRefused() {
        val loop = buffers(max = 2)
        loop.take()
        loop.take()
        assertFailsWith<LoopBufferMisuse.TooManyOut> { loop.take() }
        assertEquals(2, loop.outstanding)
    }

    private companion object {
        const val CHUNK = 1024
        const val WARM_UP = 2_000
        const val ROUNDS = 8
        const val TAKES = 1_000
    }
}
