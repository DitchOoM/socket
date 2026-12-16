package com.ditchoom.sansio

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import kotlin.concurrent.atomics.AtomicInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** A fact that holds [size] bytes and counts how often they were given back. */
internal class HeldFact(
    val n: Int,
    private val size: Int,
) : Fact(),
    ToyTraced,
    HoldsBytes {
    private val gave = AtomicInt(0)
    override val at: Where get() = Where.Delivery
    override val level: Level get() = Level.Debug
    override val held: ByteCount get() = size.bytes

    val givenBack: Int get() = gave.load()

    override fun release() {
        gave.fetchAndAdd(1)
    }

    override fun write(out: FactWriter): Unit = out.put("n", n)
}

/** What a recorder counts of the bytes its facts hold: exactly, and every one given back once. */
class RecorderBytesTests {
    private val entry = Recorder.ENTRY_BYTES

    private fun stop(facts: Int) = Recorder((facts * entry).bytes, WhenFull.Stop)

    @Test
    fun theBudgetCountsEachFactAndTheBytesItHolds_exactly() {
        val recorder = Recorder((10 * entry).bytes, WhenFull.Stop)
        recorder.add(Nanos(1), HeldFact(1, 100))
        recorder.add(Nanos(2), Tick(2))
        recorder.add(Nanos(3), HeldFact(3, 7))
        assertEquals((entry + 100 + entry + entry + 7).bytes, recorder.used)
    }

    @Test
    fun stopCutsAtTheFirstFactWhoseBytesDoNotFit_andNothingAfterItIsKept_andItsBytesAreGivenBack() {
        val recorder = stop(4)
        val first = HeldFact(1, 100)
        val tooBig = HeldFact(2, 100)
        val small = HeldFact(3, 1)
        recorder.add(Nanos(10), first)
        recorder.add(Nanos(20), tooBig)
        recorder.add(Nanos(30), small)
        recorder.add(Nanos(40), Tick(4))
        assertEquals(1, tooBig.givenBack, "the fact that did not fit gives its bytes back at once")
        assertEquals(1, small.givenBack, "a fact after the cut is not kept, even a small one that would fit")
        assertEquals(0, first.givenBack)
        assertEquals((entry + 100).bytes, recorder.used)
        val recording = recorder.recording()
        assertEquals(1, recording.all.size)
        val cut = assertIs<Handed.CutAt>(recording.handed)
        assertEquals(Nanos(20), cut.time)
        assertSame(CutWhy.BudgetSpent, cut.why)
        assertIs<Handed.CutAt>(recorder.finish(), "a cut recording never looks whole")
    }

    @Test
    fun releasingGivesBackEverythingKeptOnce_andTheRecordingSaysItIsGone() {
        val recorder = stop(8)
        val kept = (1..3).map { HeldFact(it, 10) }
        kept.forEach { recorder.add(Nanos(it.n.toLong()), it) }
        recorder.release()
        recorder.release()
        assertEquals(listOf(1, 1, 1), kept.map { it.givenBack })
        assertEquals(0.bytes, recorder.used)
        assertEquals(0, recorder.recording().all.size)
        val after = HeldFact(9, 10)
        recorder.add(Nanos(9), after)
        assertEquals(1, after.givenBack, "nothing is kept after a release")
        assertSame(CutWhy.Released, assertIs<Handed.CutAt>(recorder.recording().handed).why)
    }

    @Test
    fun aFinishedRecorderKeepsNothingMoreAndGivesBackWhatCameLate() {
        val recorder = stop(8)
        recorder.add(Nanos(1), HeldFact(1, 5))
        assertSame(Handed.Whole, recorder.finish())
        val late = HeldFact(2, 5)
        recorder.add(Nanos(2), late)
        assertEquals(1, late.givenBack)
        assertEquals(1, recorder.recording().all.size)
    }

    @Test
    fun theLastFactsNeverHoldBytes_aFactThatDoesIsGivenBackAtOnce() {
        val recorder = Recorder((8 * entry).bytes, WhenFull.DropOldest)
        val fact = HeldFact(1, 10)
        recorder.add(Nanos(1), fact)
        assertEquals(1, fact.givenBack)
        assertEquals(0, recorder.recording().all.size)
        recorder.add(Nanos(2), Tick(2))
        assertEquals(1, recorder.recording().all.size)
    }

    @Test
    fun handOverGivesBackAPartsBytesWhenItsSinkReturns_andTheBudgetIsFreeAgain() {
        val worker = HandWorker()
        val handed = ArrayList<Int>()
        val recorder = Recorder((8 * entry + 400).bytes, WhenFull.HandOver { part -> handed += part.map { (it.fact as HeldFact).n } })
        recorder.runsOn(worker)
        val facts = (1..40).map { HeldFact(it, 20) }
        for (fact in facts) {
            recorder.add(Nanos(fact.n.toLong()), fact)
            worker.runAll()
        }
        assertSame(Handed.Whole, recorder.finish())
        worker.runAll()
        assertEquals((1..40).toList(), handed, "all of them, in order, through a budget that holds eight")
        assertEquals(List(40) { 1 }, facts.map { it.givenBack }, "each fact's bytes are given back exactly once")
        assertEquals(0.bytes, recorder.used)
    }

    @Test
    fun handOverWhoseSinkIsTooSlowCutsWhenTheBytesFillTheBudget() {
        val recorder = Recorder((10 * entry).bytes, WhenFull.HandOver { })
        recorder.runsOn(HandWorker())
        val facts = (1..6).map { HeldFact(it, 2 * entry) }
        for (fact in facts) recorder.add(Nanos(fact.n.toLong()), fact)
        // each takes three entries of the ten: three fit
        assertEquals(listOf(1, 2, 3), recorder.recording().all.map { (it.fact as HeldFact).n })
        assertSame(CutWhy.SinkTooSlow, assertIs<Handed.CutAt>(recorder.finish()).why)
        assertEquals(listOf(0, 0, 0, 1, 1, 1), facts.map { it.givenBack })
        recorder.release()
        assertEquals(List(6) { 1 }, facts.map { it.givenBack })
        assertTrue(recorder.used == 0.bytes)
    }

    @Test
    fun aFactThatCouldNeverFitCutsTheRecordingEmpty() {
        val recorder = stop(4)
        val huge = HeldFact(1, 10 * entry)
        recorder.add(Nanos(5), huge)
        assertEquals(1, huge.givenBack)
        assertEquals(0, recorder.recording().all.size)
        assertEquals(Nanos(5), assertIs<Handed.CutAt>(recorder.recording().handed).time)
    }
}
