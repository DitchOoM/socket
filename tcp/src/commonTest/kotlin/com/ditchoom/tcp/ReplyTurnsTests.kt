@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.CloseableBuffer
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.managed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds

/** [ReplyTurns] in orders the test forces. */
class ReplyTurnsTests {
    private val scheduler = TestCoroutineScheduler()

    private class Counted : BufferFactory by BufferFactory.managed() {
        var out = 0

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            out++
            return One(BufferFactory.managed().allocate(size, byteOrder))
        }

        private inner class One(
            private val inner: PlatformBuffer,
        ) : PlatformBuffer by inner,
            CloseableBuffer,
            BufferWrapper {
            override var isFreed = false

            override fun wrapped(): PlatformBuffer = inner

            override fun freeNativeMemory() {
                isFreed = true
                out--
            }
        }
    }

    private val memory = Counted()

    /** The end comes while the pass takes its replies, after it has looked whose they are. */
    @Test
    fun anEndWhileThePassTakesItsReplies() {
        lateinit var turns: ReplyTurns
        var asks: () -> Unit = { }
        turns =
            ReplyTurns(memory, 1024) {
                asks()
                true
            }
        assertEquals(Queueing.Queued, turns.lend(4) { it.writeInt(1) })
        asks = { turns.end() }
        assertEquals(false, turns.takeOwed(), "whether replies go out after the end")
        assertEquals(true, turns.isOver)
        assertEquals(0, memory.out, "buffers kept")
    }

    private fun turnsTheSocketHas(): ReplyTurns {
        val turns = ReplyTurns(memory, 1024) { false }
        assertEquals(Queueing.Queued, turns.lend(4) { it.writeInt(1) })
        assertEquals(true, turns.takeOwed())
        return turns
    }

    /** Sends that gave up are forgotten while the socket still has the replies: some at most, however many there were. */
    @Test
    fun sendsThatGaveUpAreForgotten() {
        val turns = turnsTheSocketHas()
        val scope = CoroutineScope(StandardTestDispatcher(scheduler))
        scope.launch { repeat(1_000) { withTimeoutOrNull(1.milliseconds) { turns.awaitTurn() }.let { } } }
        scheduler.advanceUntilIdle()
        assertEquals(true, turns.waitersHeld <= 16, "waiters held: ${turns.waitersHeld}")
    }

    /** Those that still wait stay, in between those that give up, and are woken once. */
    @Test
    fun sendsThatWaitAreKeptAmongThoseThatGiveUp() {
        val turns = turnsTheSocketHas()
        val scope = CoroutineScope(StandardTestDispatcher(scheduler))
        val woken = ArrayList<Int>()
        repeat(100) { nth ->
            scope.launch {
                turns.awaitTurn()
                woken += nth
            }
            scope.launch { repeat(20) { withTimeoutOrNull(1.milliseconds) { turns.awaitTurn() }.let { } } }
        }
        scheduler.advanceUntilIdle()
        assertEquals(true, turns.waitersHeld <= 400, "waiters held: ${turns.waitersHeld}")
        assertEquals(emptyList(), woken)
        turns.released()
        scheduler.advanceUntilIdle()
        assertEquals((0 until 100).toList(), woken.sorted())
        assertEquals(0, turns.waitersHeld)
    }
}
