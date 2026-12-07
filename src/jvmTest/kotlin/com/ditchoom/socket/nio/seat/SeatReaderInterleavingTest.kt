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

    /**
     * `a90508af2`'s interleaving: R1 waits and is cancelled (Abandoned); R2 looks and sees Abandoned; the loop then reads
     * B for the abandoned read (Ahead, read interest dropped); R2 goes on into its wait from that stale look. R2 must get
     * exactly B, with no new arm, and the read after it must find the state Idle and read the channel inline. R2's look
     * is the state the test left; [SeatReader.awaitLoop] is R2's step after it.
     */
    @Test
    fun aReadThatSawItsAbandonedReadBeforeTheLoopDeliveredTakesExactlyThoseBytes() {
        val first = read()
        steps.runAll()
        first.cancel()
        steps.runAll()
        assertTrue(first.isCancelled)
        // R2 looked here and saw Abandoned. Then the loop reads chunk 0 for the abandoned read:
        channel.send(2)
        assertEquals(false, reader.readable(), "the loop read chunk 0, kept it and dropped read interest")
        val second =
            scope.async {
                reader.awaitLoop()
                reader.read { EndOfStream() }
            }
        steps.runAll()
        val bytes = second.getCompleted()
        assertEquals(0, idOf(bytes), "R2 got the abandoned read's chunk")
        assertEquals(1, arms.arms.get(), "R2 asked for no read interest: the loop had dropped it with nothing owed")
        val third = read()
        steps.runAll()
        assertEquals(1, third.getCompleted(), "the state was Idle: the next read read the channel inline")
        assertEquals(2, channel.handedOut)
        assertEquals(0, (bytes as Counted).frees.get(), "the seat freed the chunk R2 took")
        assertEquals(emptyList(), chunks.freedWithBytes())
    }
    /** A request and its reply: the wait after a delivery finds read interest still on and asks the loop for nothing. */
    @Test
    fun theWaitAfterADeliveryAsksTheLoopForNothing() {
        val first = read()
        steps.runAll()
        channel.send(1)
        assertEquals(true, reader.readable(), "the loop delivered a short chunk and kept read interest for the next wait")
        steps.runAll()
        assertEquals(0, first.getCompleted())
        val second = read()
        steps.runAll()
        assertEquals(1, arms.arms.get(), "the second wait cost a hop to the loop to turn read interest on again")
        channel.send(1)
        assertEquals(true, reader.readable())
        steps.runAll()
        assertEquals(1, second.getCompleted())
    }

    /**
     * The race the kept interest opens: the reader's inline read finds nothing, and before its wait is published the
     * loop sees the channel readable with nobody owed the bytes and drops read interest. The wait must ask for it
     * again, or it waits with interest off and nothing will ever wake it.
     */
    @Test
    fun aWaitPublishedAfterTheLoopDroppedIdleInterestAsksForItAgain() {
        var between: () -> Unit = {}
        val hooked =
            ChannelRead { into ->
                channel.read(into).also {
                    if (it == 0) {
                        val run = between
                        between = {}
                        run()
                    }
                }
            }
        val seat = SeatReader(hooked, chunks, arms)
        fun read() = scope.async { idOf(seat.read { EndOfStream() }) }
        val first = read()
        steps.runAll()
        channel.send(1)
        seat.readable()
        steps.runAll()
        assertEquals(0, first.getCompleted())
        val armsBefore = arms.arms.get()
        // The loop's turn lands between the second read's empty inline read and its wait.
        between = { assertEquals(false, seat.readable(), "readiness with nobody owed the bytes drops read interest") }
        val second = read()
        steps.runAll()
        assertEquals(armsBefore + 1, arms.arms.get(), "the wait after the drop did not ask for read interest: stranded")
        channel.send(1)
        seat.readable()
        steps.runAll()
        assertEquals(1, second.getCompleted())
    }

    /** Bytes arrive while a delivery still waits to be taken: the loop drops interest, and the wait after them arms again. */
    @Test
    fun bytesThatArriveWhileADeliveryWaitsToBeTakenDropInterestAndTheNextWaitArms() {
        val first = read()
        steps.runAll()
        channel.send(2)
        reader.readable()
        val armsBefore = arms.arms.get()
        assertEquals(false, reader.readable(), "readiness while the delivery waits to be taken drops read interest")
        steps.runAll()
        assertEquals(0, first.getCompleted())
        val second = read()
        steps.runAll()
        assertEquals(1, second.getCompleted(), "the next read took the queued chunk inline")
        val third = read()
        steps.runAll()
        assertEquals(armsBefore + 1, arms.arms.get(), "the wait after the drop asked for read interest again")
        channel.send(1)
        reader.readable()
        steps.runAll()
        assertEquals(2, third.getCompleted())
        assertEquals(emptyList(), chunks.freedWithBytes())
    }
}
