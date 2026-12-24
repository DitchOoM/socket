@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class, InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.sharedPoolRunsOut
import com.ditchoom.buffer.writeText
import com.ditchoom.outcome.Failure
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What a recording's budget counts is the memory it keeps from the pool, not only the bytes it was given: a pool lends whole cells, and
 * the names and values of a request's fields are many tiny pieces. Measured on the pool.
 */
class RecordingMemoryTests {
    private val before = poolBytesOut()

    private fun poolBytesOut(): Long = sharedPoolRunsOut().sumOf { it.runSize.toLong() * it.out }

    private fun held(): Long = poolBytesOut() - before

    private val still =
        object : Clock {
            override fun now(): Nanos = Nanos(1)

            override suspend fun sleepUntil(time: Nanos) = Unit
        }

    private val at = Where.Session("toy#1")

    private fun recording(recorder: Recorder<FromStart>) = Replaying.of(recorder, still, BufferPool.io) as Replaying.On

    /** As an HTTP call says itself: a target, and a name and a value for each field. */
    private class Request(
        private val texts: List<String>,
    ) : Op() {
        override fun save(into: CallBuilder) {
            val _ = into.kind("send")
            for (text in texts) into.text(text)
        }

        override fun run(now: Nanos) = Unit

        override fun settled(outcome: OpResult) = Unit

        override fun ended(end: Failure) = Unit
    }

    private val request = Request(listOf("POST", "https://a.example/echo") + List(5) { listOf("x-name-$it", "value $it") }.flatten())

    private fun bytesOf(text: String) =
        BufferFactory.managed().allocate(1.KiB).also {
            it.writeText(text)
            it.resetForRead()
        }

    private fun ReplayLane.keeps(
        seq: Long,
        op: Op,
    ) = submitted(seq, describe(op))

    private fun Recorder<FromStart>.countedBytes(): Long = used.inWholeBytes - recording().all.size * Recorder.ENTRY_BYTES.toLong()

    @Test
    fun manyTinyPiecesHoldExactlyWhatTheBudgetCounts() {
        val recorder = Recorder(8.MiB, WhenFull.Stop)
        val on = recording(recorder)
        val lane = Keeping(on, at)
        val below = on.lane(at, "tcp")
        repeat(200) {
            lane.keeps(it.toLong(), request)
            below.tell("read", bytesOf("a record of 24 bytes ..."), 1L)
        }
        assertEquals(held(), recorder.countedBytes())
        recorder.release()
        assertEquals(0L, held(), "released")
    }

    @Test
    fun smallPiecesOfManyFactsShareCells() {
        val recorder = Recorder(8.MiB, WhenFull.Stop)
        val on = recording(recorder)
        val lane = Keeping(on, at)
        val below = on.lane(at, "tcp")
        repeat(200) {
            lane.keeps(it.toLong(), request)
            below.tell("read", bytesOf("a record of 24 bytes ..."), 1L)
        }
        val said = recorder.recording().all.sumOf { (it.fact as HoldsBytes).held.inWholeBytes }
        val held = held()
        recorder.release()
        assertTrue(held < said + said / 8 + 2 * KeptPieces.SHARED, "$held B held for $said B of pieces")
    }

    /** A piece that outlives the recorder's own hold on its cell keeps the cell, and the last one gives it back. */
    @Test
    fun aFullCellIsKeptUntilItsLastPieceGoes() {
        val recorder = Recorder(8.MiB, WhenFull.Stop)
        val pieces = recorder.piecesIn(BufferPool.io)
        val made = List(9) { pieces.room(KeptPieces.SMALL) }
        assertEquals(2L * KeptPieces.SHARED, held(), "eight in the first cell")
        for (piece in made.take(7)) piece.freeNativeMemory()
        assertEquals(2L * KeptPieces.SHARED, held())
        made[7].freeNativeMemory()
        made[7].freeNativeMemory()
        assertEquals(1L * KeptPieces.SHARED, held(), "freed twice counts once")
        recorder.release()
        assertEquals(1L * KeptPieces.SHARED, held(), "the ninth is still used")
        made[8].freeNativeMemory()
        assertEquals(0L, held())
    }

    @Test
    fun aRecordingNeverHoldsMoreOfThePoolThanItsBudget() {
        val budget = 64.KiB
        val recorder = Recorder(budget, WhenFull.Stop)
        val lane = Keeping(recording(recorder), at)
        repeat(1_000) { lane.keeps(it.toLong(), request) }
        val held = held()
        assertIs<Handed.CutAt>(recorder.recording().handed)
        recorder.release()
        assertTrue(held <= budget.inWholeBytes, "holds $held B of a budget of $budget")
        assertEquals(0L, held(), "released")
    }

    @Test
    fun theTextsOfACallReadBackAsTheyWereSaid() {
        val texts = listOf("", "GET", "h\u00e9llo \u20ac", "", "x".repeat(5_000), "end")
        val recorder = Recorder(8.MiB, WhenFull.Stop)
        Keeping(recording(recorder), at).keeps(0L, Request(texts))
        val call =
            (
                recorder
                    .recording()
                    .all
                    .single()
                    .fact as Submitted
            ).call
        assertEquals(texts, List(call.partCount) { call.textOf(it) })
        recorder.release()
        assertEquals(0L, held(), "released")
    }

    @Test
    fun aCallThatDidNotSayItsKindHoldsNothing() {
        val unnamed =
            object : Op() {
                override fun save(into: CallBuilder) {
                    val _ = into.text("lost").content(bytesOf("lost too"))
                }

                override fun run(now: Nanos) = Unit

                override fun settled(outcome: OpResult) = Unit

                override fun ended(end: Failure) = Unit
            }
        val recorder = Recorder(8.MiB, WhenFull.Stop)
        val lane = Keeping(recording(recorder), at)
        repeat(100) { lane.keeps(it.toLong(), unnamed) }
        assertTrue(held() <= 1L * KeptPieces.SHARED, "no more than the cell that is open: ${held()}")
        recorder.release()
        assertEquals(0L, held(), "released")
    }

    @Test
    fun aRecordingReadBackHoldsNoMoreThanTheOneThatWasMade() {
        val recorder = Recorder(8.MiB, WhenFull.Stop)
        val below = recording(recorder).lane(at, "tcp")
        repeat(200) { below.tell("read", bytesOf("a record of 24 bytes ..."), 1L) }
        val made = held()
        val file = recorder.recording().encode(BufferFactory.managed(), "toy/1", RealBytesOnCi.Allow)
        recorder.release()
        val back = assertIs<ReadBack.Replayable>(RecordingFile.read(file, BufferPool.io))
        val read = held()
        back.release()
        assertEquals(made, read)
        assertEquals(0L, held(), "released")
    }
}
