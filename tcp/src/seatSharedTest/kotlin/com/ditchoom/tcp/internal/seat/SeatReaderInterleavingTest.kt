package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.io.chunk.NotNow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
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
        assertEquals(1, arms.armCount, "the reader found nothing inline and waits on the loop")
        channel.send(2)
        assertEquals(true, reader.readable(), "the loop read chunk 0, handed it over and kept read interest")
        // The deadline fires after the loop delivered and before the reader's dispatcher ran it.
        first.cancel()
        steps.runAll()
        assertTrue(first.isCancelled)
        val second = read()
        steps.runAll()
        assertEquals(0, second.getCompleted(), "the next read gets the chunk the loop read for the cancelled one")
        val third = read()
        steps.runAll()
        assertEquals(true, reader.readable(), "the channel is readable still: the poller says so again, and the third read waits for it")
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
        assertEquals(true, reader.readable(), "the loop read chunk 0 for the abandoned read and kept it")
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
        assertEquals(1, arms.armCount, "the abandoned read's interest served the next read")
        assertEquals(emptyList(), chunks.freedWithBytes())
    }

    /**
     * `a90508af2`'s interleaving: R1 waits and is cancelled (Abandoned); R2 looks and sees Abandoned; the loop then reads
     * B for the abandoned read (Ahead); R2 goes on into its wait from that stale look. R2 must get exactly B, with no
     * new arm, and the read after it must find the state Idle. R2's look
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
        assertEquals(true, reader.readable(), "the loop read chunk 0 and kept it, and read interest")
        val second =
            scope.async {
                reader.awaitLoop()
                reader.read { EndOfStream() }
            }
        steps.runAll()
        val bytes = second.getCompleted()
        assertEquals(0, idOf(bytes), "R2 got the abandoned read's chunk")
        assertEquals(1, arms.armCount, "R2 asked for no read interest: the loop kept it on")
        val third = read()
        steps.runAll()
        assertEquals(true, reader.readable())
        steps.runAll()
        assertEquals(1, third.getCompleted(), "the state was Idle: the next read waited for the loop, which watched the channel still")
        assertEquals(2, channel.handedOut)
        assertEquals(0, (bytes as Counted).freeCount, "the seat freed the chunk R2 took")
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
        assertEquals(1, arms.armCount, "the second wait cost a hop to the loop to turn read interest on again")
        channel.send(1)
        assertEquals(true, reader.readable())
        steps.runAll()
        assertEquals(1, second.getCompleted())
    }

    /**
     * The race the kept interest opens: the reader sees interest on, and before its wait is published the loop sees the channel
     * readable with nobody owed the bytes and drops interest. The wait must ask for it again, or it waits with interest off and nothing
     * will ever wake it. The reader's look is the state the test left; [SeatReader.awaitLoop] is its step after it.
     */
    @Test
    fun aWaitPublishedAfterTheLoopDroppedIdleInterestAsksForItAgain() {
        drainedOnce()
        // The reader looked here and saw interest on. Then bytes come, and the loop's turn:
        channel.send(1)
        assertEquals(false, reader.readable(), "readiness with nobody owed the bytes drops read interest")
        val second =
            scope.async {
                reader.awaitLoop()
                idOf(reader.read { EndOfStream() })
            }
        steps.runAll()
        assertEquals(2, arms.armCount, "the wait after the drop did not ask for read interest: stranded")
        assertEquals(true, reader.readable(), "the poller reports the bytes that are there still")
        steps.runAll()
        assertEquals(1, second.getCompleted())
    }

    /** A reader that got one short chunk from the loop, with a scripted channel and the loop's interest still on. */
    private fun drainedOnce() {
        val first = read()
        steps.runAll()
        channel.send(1)
        assertEquals(true, reader.readable(), "a short chunk emptied the channel, and interest stays")
        steps.runAll()
        assertEquals(0, first.getCompleted())
    }

    /** A chunk that did not fill its buffer emptied the channel: the read after it would only be told so. */
    @Test
    fun aReadAfterAChunkThatEmptiedTheChannelDoesNotAskItAgain() {
        drainedOnce()
        val asks = channel.asks
        val second = read()
        steps.runAll()
        assertEquals(asks, channel.asks, "the channel was asked for bytes that the last chunk had shown are not there")
        channel.send(1)
        assertEquals(true, reader.readable())
        steps.runAll()
        assertEquals(1, second.getCompleted())
        assertEquals(asks + 1, channel.asks, "one arrival is one call")
        assertEquals(1, arms.armCount)
    }

    /** Bytes that came between the short chunk and the read, seen by the loop before the read: interest went off, so the read must look. */
    @Test
    fun bytesTheLoopSawBeforeTheReadAreReadWithNoWait() {
        drainedOnce()
        channel.send(1)
        assertEquals(false, reader.readable(), "nobody waits: the loop leaves them to the reader and stops watching")
        val second = read()
        steps.runAll()
        assertEquals(1, second.getCompleted(), "a read waited for bytes that no poller will report")
    }

    /** The same bytes, which the loop has not seen when the wait begins: the poller reports what is there, so the wait is told. */
    @Test
    fun bytesThereBeforeTheWaitThatTheLoopHasNotSeenYetReachTheWait() {
        drainedOnce()
        channel.send(1)
        val second = read()
        steps.runAll()
        assertTrue(second.isActive)
        assertEquals(true, reader.readable())
        steps.runAll()
        assertEquals(1, second.getCompleted())
    }

    /** Data and the end of the stream arrive at once: the short chunk hides the end behind it, and the poller reports the end. */
    @Test
    fun anEndThatArrivedWithTheBytesIsToldToTheNextReadWhicheverSideMeetsIt() {
        for (loopFirst in listOf(true, false)) {
            val channel = ScriptedChannel()
            val reader = SeatReader(channel, chunks, arms)

            fun read() = scope.async { runCatching { idOf(reader.read { EndOfStream() }) } }
            val first = read()
            steps.runAll()
            channel.send(1)
            channel.finish()
            assertEquals(true, reader.readable(), "the chunk is short, and says nothing of an end")
            steps.runAll()
            assertEquals(0, first.getCompleted().getOrThrow())
            if (loopFirst) assertEquals(false, reader.readable(), "the end is there and nobody waits")
            val second = read()
            steps.runAll()
            if (!loopFirst) {
                assertEquals(false, reader.readable(), "the loop read the end for the wait")
                steps.runAll()
            }
            assertTrue(second.getCompleted().exceptionOrNull() is EndOfStream, "loop first: $loopFirst")
        }
    }

    /** A read that waited without a look is cancelled as bytes come: they are the next read's. */
    @Test
    fun aWaitWithNoLookThatIsCancelledLosesNoBytes() {
        drainedOnce()
        val second = read()
        steps.runAll()
        second.cancel()
        channel.send(1)
        assertEquals(true, reader.readable(), "the loop read for the wait before its reader learned of the cancel")
        steps.runAll()
        assertTrue(second.isCancelled)
        val third = read()
        steps.runAll()
        assertEquals(1, third.getCompleted())
        assertEquals(emptyList(), chunks.freedWithBytes())
    }

    /** A half-close looks for a loss: it asks the channel, whatever the last chunk showed. */
    @Test
    fun aLookThatIsNoReadAsksTheChannelAfterAShortChunkToo() {
        drainedOnce()
        assertSame(NotNow, reader.readNow { EndOfStream() })
        channel.finish()
        assertSame(NotNow, reader.readNow { EndOfStream() }, "a read goes on to its wait, which is told of the end")
        assertTrue(reader.look { EndOfStream() } is EndOfStream)
    }

    /** Bytes arrive while a delivery still waits to be taken: the loop drops interest, and the wait after them arms again. */
    @Test
    fun bytesThatArriveWhileADeliveryWaitsToBeTakenDropInterestAndTheNextWaitArms() {
        val first = read()
        steps.runAll()
        channel.send(2)
        reader.readable()
        val armsBefore = arms.armCount
        assertEquals(false, reader.readable(), "readiness while the delivery waits to be taken drops read interest")
        steps.runAll()
        assertEquals(0, first.getCompleted())
        val second = read()
        steps.runAll()
        assertEquals(1, second.getCompleted(), "the next read took the queued chunk inline")
        val third = read()
        steps.runAll()
        assertEquals(armsBefore + 1, arms.armCount, "the wait after the drop asked for read interest again")
        channel.send(1)
        reader.readable()
        steps.runAll()
        assertEquals(2, third.getCompleted())
        assertEquals(emptyList(), chunks.freedWithBytes())
    }
}
