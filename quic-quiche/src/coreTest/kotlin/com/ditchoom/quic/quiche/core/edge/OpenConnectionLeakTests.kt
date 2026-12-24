package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * What an open connection holds for its streams once they have ended, read while it is still open: a stream table that lets
 * go of finished streams, read buffers and send chunks back from where they came, parked readers and open leases gone.
 * A close frees everything, so no count taken after one shows a stream a connection kept. Each test runs one ending of a
 * stream on both ends of one client and server connection, many times, and waits by condition until the counts settle;
 * both ends must then hold a fixed, small amount that does not grow from the first thousand streams to the second.
 */
class OpenConnectionLeakTests {
    @Test
    fun dataAndFinTakenByOneReadLeaveNothingHeld() = runOpen(OpenEndings.oneRead())

    @Test
    fun aFinInALaterPacketThanTheDataLeavesNothingHeld() = runOpen(OpenEndings.finLater)

    @Test
    fun aReadThatKeepsBytesAndALaterReadThatTakesThemLeaveNothingHeld() = runOpen(OpenEndings.keepThenTake)

    @Test
    fun receiveWithADecoderLeavesNothingHeld() = runOpen(OpenEndings.decoder)

    @Test
    fun readEachLeavesNothingHeld() = runOpen(OpenEndings.each)

    @Test
    fun theDeprecatedReadLeavesNothingHeld() = runOpen(OpenEndings.deprecatedRead)

    @Test
    fun aHandlerThatReturnsWithUnreadBytesLeavesNothingHeld() = runOpen(OpenEndings.handlerReturnsUnread)

    @Test
    fun aPeerResetMidDataSeenByTheClientLeavesNothingHeld() = runOpen(OpenEndings.peerResetSeenByClient)

    @Test
    fun aPeerResetMidDataSeenByTheServerLeavesNothingHeld() = runOpen(OpenEndings.peerResetSeenByServer)

    @Test
    fun ourResetLeavesNothingHeld() = runOpen(OpenEndings.ourReset)

    @Test
    fun ourStopOfReadingLeavesNothingHeld() = runOpen(OpenEndings.ourStop())

    @Test
    fun aCallerCancelledWhileParkedInReadLeavesNothingHeld() = runOpen(OpenEndings.cancelledInRead)

    @Test
    fun aCallerCancelledWhileParkedInSendLeavesNothingHeld() = runOpen(OpenEndings.cancelledInSend(), each = 200)

    @Test
    fun aReadDeadlinePassedLeavesNothingHeld() = runOpen(OpenEndings.deadlinePassed)

    @Test
    fun unidirectionalStreamsBothWaysLeaveNothingHeld() = runOpen(OpenEndings.unidirectional)

    @Test
    fun aStreamOpenedAndNeverUsedThenAbortedLeavesNothingHeld() = runOpen(OpenEndings.neverUsedAborted())

    @Test
    fun aStreamOpenedAndNeverUsedThenClosedByTheBlockFormLeavesNothingHeld() = runOpen(OpenEndings.neverUsedInBlock)

    /**
     * A stream the caller drops without a read or a close is the caller's to close: openStream says the connection resets
     * it only when the connection's block ends, so its table entry is kept by design. What must hold is that the read
     * buffers do not grow, and that closing the dropped streams lets every count settle while the connection stays open.
     */
    @Test
    fun aDroppedStreamIsKeptUntilItsCallerClosesItAndThenLeavesNothingHeld() =
        recordedBlocking {
            openPair(OpenEndings.dropped) { run, idle ->
                run.drive(0, DROPPED)
                val dropped = run.settle("$DROPPED dropped streams", idle)
                println("OPEN-LEAK dropped streams: $DROPPED dropped, still held: $dropped")
                val kept = run.kept()
                kotlin.test.assertEquals(DROPPED, kept.size, "the streams the run dropped")
                kept.forEach {
                    it.send.closeWrite()
                    it.receive.stop(QuicAppErrorCode(77))
                }
                val closed = run.settle("the dropped streams closed", idle)
                kotlin.test.assertEquals(0, closed.client?.streams, "client entries after the callers closed their streams")
            }
        }

    /**
     * The gate tells a send chunk from a read by where the buffer came from, not by its size: a read handed to its caller at the
     * first read size is as large as a stream's first send chunk, and must not hide one. One chunk the send queues made and
     * nobody freed turns the gate red while a read of that size is in its caller's hand and after it returned; freed, it is green again.
     */
    @Test
    fun oneLeakedSendChunkIsSeenAmongHandedReadsOfItsSize() =
        recordedBlocking {
            val letGo = CompletableDeferred<Unit>()
            val inHand = CompletableDeferred<Unit>()
            openPair(OpenEndings.oneHeldAndManyRead(inHand, letGo)) { run, idle ->
                val held = launch { run.drive(0, 1) }
                inHand.await()
                run.drive(1, WARM_UP)
                val planted = run.clientCore.chunkFactory.allocate(OUTBOX_FIRST_COPY_CHUNK.bytes)
                try {
                    val beside =
                        assertFailsWith<AssertionError> { run.settle("a planted send chunk beside a read", idle, window = HELD_OFF) }
                    assertTrue("handed=1" in beside.message.orEmpty(), "a read is in its caller's hand: ${beside.message}")
                    assertTrue("sendChunks=1" in beside.message.orEmpty(), "the failure names the chunk: ${beside.message}")
                    letGo.complete(Unit)
                    held.join()
                    val alone = assertFailsWith<AssertionError> { run.settle("the read returned", idle, window = HELD_OFF) }
                    assertTrue("sendChunks=1" in alone.message.orEmpty(), "the failure names the chunk: ${alone.message}")
                } finally {
                    planted.freeNativeMemory()
                }
                assertEquals(0, run.settle("the planted chunk freed", idle).client?.chunks, "client send chunks once it was freed")
            }
        }

    /**
     * Reads whose blocks overlapped, and after them only streams that end in a reset, whose reads are handed nothing. While the blocks
     * run each read is counted as in its caller's hand; once they returned none is, whatever the connection still lists.
     */
    @Test
    fun readsInTheirCallersHandAreSeenUntilTheirBlocksReturn() =
        recordedBlocking {
            val letGo = CompletableDeferred<Unit>()
            val inHand = List(OVERLAPPED) { CompletableDeferred<Unit>() }
            openPair(OpenEndings.overlappedThenResets(inHand, letGo)) { run, idle ->
                val reads = launch { run.drive(0, OVERLAPPED) }
                inHand.forEach { it.await() }
                val failure = assertFailsWith<AssertionError> { run.settle("reads held in their blocks", idle, window = HELD_OFF) }
                assertTrue("handed=$OVERLAPPED" in failure.message.orEmpty(), "the failure counts the reads: ${failure.message}")
                letGo.complete(Unit)
                reads.join()
                run.settle("their blocks returned", idle)
                run.drive(OVERLAPPED, OVERLAPPED + WARM_UP)
                run.settle("$WARM_UP streams reset", idle)
            }
        }

    /** A read that stays long in its block does not make the connection remember the streams that come and go meanwhile. */
    @Test
    fun streamsThatComeAndGoWhileOneReadIsInItsBlockLeaveNoTrace() =
        recordedBlocking {
            val letGo = CompletableDeferred<Unit>()
            val inHand = listOf(CompletableDeferred<Unit>())
            openPair(OpenEndings.oneHeldAndManyRead(inHand.single(), letGo)) { run, idle ->
                val held = launch { run.drive(0, 1) }
                inHand.single().await()
                run.drive(1, MANY)
                val now = checkNotNull(run.held().client) { "the client's connection ended" }
                assertEquals(1, now.handed, "reads in their caller's hand: $now")
                assertTrue(now.listed <= CONCURRENCY + 1, "listed after $MANY streams, at most $CONCURRENCY at once: $now")
                letGo.complete(Unit)
                held.join()
                run.settle("the held read returned", idle)
            }
        }

    private companion object {
        const val MANY = 10_000

        /** More reads at once than the list keeps of reads that never overlap. */
        const val OVERLAPPED = 8

        const val DROPPED = 300

        /** The run had settled before the chunk was planted, so a chunk nobody frees keeps it from settling at any window. */
        val HELD_OFF = 300.milliseconds
    }
}
