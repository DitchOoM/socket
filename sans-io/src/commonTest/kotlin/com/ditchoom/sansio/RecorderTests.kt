package com.ditchoom.sansio

import com.ditchoom.buffer.bytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame

internal interface ToyTraced : Observed

/** A fact that exists only in a trace, by its number. */
internal class Tick(
    val n: Int,
) : Fact(),
    ToyTraced {
    override val at: Where get() = Where.Delivery
    override val level: Level get() = Level.Debug

    override fun write(out: FactWriter): Unit = out.put("n", n)
}

/** A notable fact of another layer. */
internal class Other(
    val n: Int,
) : Fact() {
    override val level: Level get() = Level.Info
    override val at: Where get() = Where.Delivery

    override fun write(out: FactWriter): Unit = out.put("n", n)
}

internal object ToyLayer : Layer<ToyTraced>("Toy", { it is ToyTraced })

/** A hand-run worker: the job a recorder asks for runs when the test says. */
internal class HandWorker : RecorderWorker {
    val jobs = ArrayList<() -> Unit>()

    override fun run(job: () -> Unit) {
        jobs += job
    }

    fun runAll() {
        while (jobs.isNotEmpty()) jobs.removeAt(0)()
    }
}

private fun Recorder<*>.put(n: Int) = add(Nanos(n.toLong() * 10), Tick(n))

private fun Recording<*>.numbers(): List<Int> = all.map { (it.fact as Tick).n }

/** [Recorder] and what it does when full, every case forced, never waited for. */
class RecorderTests {
    private val three = (3 * Recorder.ENTRY_BYTES).bytes

    @Test
    fun stopKeepsTheStartCompleteAndStopsForGood_atTheFirstFactThatDidNotFit() {
        val recorder = Recorder(three, WhenFull.Stop)
        assertEquals(3, recorder.capacity)
        for (n in 1..7) recorder.put(n)
        val recording = recorder.recording()
        assertEquals(listOf(1, 2, 3), recording.numbers())
        val cut = recording.handed
        assertIs<Handed.CutAt>(cut)
        assertEquals(Nanos(40), cut.time, "the time of fact 4, the first that did not fit")
        assertSame(CutWhy.BudgetSpent, cut.why)
        assertEquals(listOf(1, 2, 3), recorder.recording().numbers(), "later facts change nothing")
        assertIs<Handed.CutAt>(recorder.finish())
    }

    @Test
    fun stopThatNeverFilledIsWhole() {
        val recorder = Recorder(three, WhenFull.Stop)
        recorder.put(1)
        assertSame(Handed.Whole, recorder.recording().handed)
        assertSame(Handed.Whole, recorder.finish())
    }

    @Test
    fun dropOldestKeepsTheLastFacts_inOrder_andCountsWhatItPushedOut() {
        val recorder = Recorder(three, WhenFull.DropOldest)
        for (n in 1..8) recorder.put(n)
        val recording = recorder.recording()
        assertEquals(listOf(6, 7, 8), recording.numbers())
        assertEquals(5L, recording.droppedOldest)
        assertSame(Handed.Whole, recording.handed)
    }

    @Test
    fun dropOldestThatNeverFilledKeepsEverythingAndDropsNone() {
        val recorder = Recorder(three, WhenFull.DropOldest)
        recorder.put(1)
        recorder.put(2)
        assertEquals(listOf(1, 2), recorder.recording().numbers())
        assertEquals(0L, recorder.recording().droppedOldest)
    }

    @Test
    fun handOverGivesPartsToTheSinkOnTheWorker_inOrder_andReusesTheMemory() {
        val parts = ArrayList<List<Int>>()
        val worker = HandWorker()
        val recorder = Recorder((8 * Recorder.ENTRY_BYTES).bytes, WhenFull.HandOver { part -> parts += part.map { (it.fact as Tick).n } })
        recorder.runsOn(worker)
        // two facts make a part (a quarter of eight): the worker is asked for, and has not run
        recorder.put(1)
        assertEquals(0, worker.jobs.size)
        recorder.put(2)
        assertEquals(1, worker.jobs.size)
        assertEquals(emptyList(), parts, "the sink is called on the worker, never on the recording thread")
        worker.runAll()
        assertEquals(listOf(listOf(1, 2)), parts)
        // the memory is reused: far more facts than the budget, one part at a time, none lost
        for (n in 3..40) {
            recorder.put(n)
            worker.runAll()
        }
        assertSame(Handed.Whole, recorder.finish())
        worker.runAll()
        assertEquals((1..40).toList(), parts.flatten())
    }

    @Test
    fun handOverWhoseSinkIsTooSlowEndsThereAndSaysSo_andNeverBlocks() {
        val recorder = Recorder((4 * Recorder.ENTRY_BYTES).bytes, WhenFull.HandOver { })
        recorder.runsOn(HandWorker())
        // the worker never runs: the sink took nothing
        for (n in 1..9) recorder.put(n)
        val recording = recorder.recording()
        assertEquals(listOf(1, 2, 3, 4), recording.numbers())
        val cut = recording.handed
        assertIs<Handed.CutAt>(cut)
        assertEquals(Nanos(50), cut.time)
        assertSame(CutWhy.SinkTooSlow, cut.why)
    }

    @Test
    fun handOverWithNoWorkerKeepsTheStartUntilItsBudgetIsSpent() {
        val recorder = Recorder((4 * Recorder.ENTRY_BYTES).bytes, WhenFull.HandOver { })
        for (n in 1..6) recorder.put(n)
        assertEquals(listOf(1, 2, 3, 4), recorder.recording().numbers())
        assertSame(CutWhy.SinkTooSlow, assertIs<Handed.CutAt>(recorder.finish()).why)
    }

    @Test
    fun aSinkThatThrowsEndsTheRecording_andTheThrowDoesNotReachTheRecorder() {
        val boom = IllegalStateException("disk full: secret path")
        var calls = 0
        val worker = HandWorker()
        val recorder =
            Recorder(
                (8 * Recorder.ENTRY_BYTES).bytes,
                WhenFull.HandOver {
                    calls++
                    throw boom
                },
            )
        recorder.runsOn(worker)
        recorder.put(1)
        recorder.put(2)
        worker.runAll()
        for (n in 3..6) {
            recorder.put(n)
            worker.runAll()
        }
        assertEquals(1, calls, "a sink that failed is not called again")
        val cut = assertIs<Handed.CutAt>(recorder.finish())
        assertEquals(Nanos(10), cut.time, "complete up to the first fact of the part the sink refused")
        val why = assertIs<CutWhy.SinkFailed>(cut.why)
        assertSame(boom, why.cause)
        assertFalse(cut.toString().contains("secret"), "a cut prints the type of what was thrown, not its message: $cut")
    }

    @Test
    fun finishHandsOnWhatIsLeft_whenAWorkerIsAlreadyDraining_theDrainTakesTheRest() {
        val parts = ArrayList<List<Int>>()
        val worker = HandWorker()
        val recorder = Recorder((8 * Recorder.ENTRY_BYTES).bytes, WhenFull.HandOver { part -> parts += part.map { (it.fact as Tick).n } })
        recorder.runsOn(worker)
        recorder.put(1)
        recorder.put(2)
        recorder.put(3)
        assertSame(Handed.Whole, recorder.finish())
        recorder.put(4)
        worker.runAll()
        assertEquals(listOf(1, 2, 3), parts.flatten(), "nothing is kept after the end")
    }

    @Test
    fun theFactsOfOneLayerAreSeparatedFromTheRest() {
        val recorder = Recorder((8 * Recorder.ENTRY_BYTES).bytes, WhenFull.Stop)
        recorder.add(Nanos(1), Tick(1))
        recorder.add(Nanos(2), Other(2))
        val all = recorder.recording()
        assertEquals(2, all.all.size)
        assertEquals(1, all.of(ToyLayer).size)
        assertEquals(1, all.of(ToyLayer.Debug + Sessions.Debug).size, "Other is in neither layer")
    }

    @Test
    fun aTinyBudgetStillHoldsTwoFacts() {
        assertEquals(2, Recorder(0.bytes, WhenFull.Stop).capacity)
    }
}
