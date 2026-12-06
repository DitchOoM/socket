package com.ditchoom.socket.nio.seat

import com.ditchoom.buffer.PlatformBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [SeatReader]'s hand-offs, each forced by stepping the reader's dispatcher by hand: the loop's side runs on the test
 * thread at a chosen moment, and a reader runs only when the test runs its dispatcher. No timing, no loops of tries.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SeatReaderInterleavingTest {
    private val channel = ScriptedChannel()
    private val chunks = CountingChunks()
    private val arms = CountingArms()
    private val reader = SeatReader(channel, chunks, arms)
    private val steps = SteppedDispatcher()
    private val scope = CoroutineScope(steps)

    private fun idOf(buffer: PlatformBuffer): Int = buffer[0].toInt() - 1

    private fun read() = scope.async { idOf(reader.read { EndOfStream() }) }

    @Test
    fun aDeadlineThatFiresAfterTheLoopDeliveredLeavesTheBytesForTheNextRead() {
        val first = read()
        steps.runAll()
        assertEquals(1, arms.arms.get(), "the reader found nothing inline and waits on the loop")
        channel.send(2)
        assertEquals(false, reader.readable(), "the loop read chunk 0 and handed it over")
        // The deadline fires after the loop delivered and before the reader's dispatcher ran it.
        first.cancel()
        steps.runAll()
        assertTrue(first.isCancelled)
        val second = read()
        steps.runAll()
        assertEquals(0, second.getCompleted(), "the next read gets the chunk the loop read for the cancelled one")
        val third = read()
        steps.runAll()
        assertEquals(1, third.getCompleted())
        assertEquals(emptyList(), chunks.freedWithBytes(), "the seat freed a chunk nobody read")
    }

    @Test
    fun aReaderAlreadyCancelledTakesNothingAndTheNextReadGetsTheBytesReadAhead() {
        val first = read()
        steps.runAll()
        first.cancel()
        steps.runAll()
        channel.send(2)
        assertEquals(false, reader.readable(), "the loop read chunk 0 for the abandoned read and kept it")
        val cancelled =
            scope.async(start = CoroutineStart.UNDISPATCHED) {
                currentCoroutineContext().cancel()
                idOf(reader.read { EndOfStream() })
            }
        steps.runAll()
        assertTrue(cancelled.isCancelled)
        val live = read()
        steps.runAll()
        assertEquals(0, live.getCompleted(), "a cancelled caller took the bytes read ahead")
        assertEquals(1, arms.arms.get(), "the abandoned read's interest served the next read")
        assertEquals(emptyList(), chunks.freedWithBytes())
    }
}
