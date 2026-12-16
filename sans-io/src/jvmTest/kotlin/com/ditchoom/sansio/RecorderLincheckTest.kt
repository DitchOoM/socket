package com.ditchoom.sansio

import com.ditchoom.buffer.bytes
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * [Recorder], model checked: any thread records into one, and any thread reads it. [Validate], at the end of every
 * scenario: of a [WhenFull.DropOldest] recorder, what is kept is exactly the last facts told, in order, none twice and no
 * stale one over a newer; of a [WhenFull.Stop] recorder, exactly the first, with a cut when more were told. A reading in the
 * middle sees only whole, ordered facts.
 *
 * [UnguardedLatestModel] is the control: a ring that stores its ticket's fact without looking at what is there, so a slow
 * writer puts an old fact over a newer one. It MUST fail; if it passes, this check has stopped exploring that race.
 */
@Param(name = "n", gen = IntGen::class, conf = "1:3")
abstract class RecorderModel {
    protected val told = AtomicInteger()

    protected abstract fun add(n: Int)

    protected abstract fun kept(): List<Long>

    @Operation
    fun record(
        @Param(name = "n") n: Int,
    ) {
        told.incrementAndGet()
        add(n)
    }

    @Operation
    fun read() {
        val seqs = kept()
        for (i in 1 until seqs.size) check(seqs[i - 1] < seqs[i]) { "not in order: $seqs" }
    }

    companion object {
        const val CAPACITY = 2
        val Budget = (CAPACITY * Recorder.ENTRY_BYTES).bytes
    }
}

class LatestRecorderModel : RecorderModel() {
    private val recorder = Recorder(Budget, WhenFull.DropOldest)

    override fun add(n: Int) = recorder.add(Nanos(n.toLong()), Tick(n))

    override fun kept(): List<Long> = recorder.recording().all.map { it.seq }

    @Validate
    fun theLastFactsToldAreKept() {
        val count = told.get()
        val seqs = kept()
        val expected = (maxOf(0, count - CAPACITY) until count).map { it.toLong() }
        check(seqs == expected) { "told $count, kept $seqs, expected $expected" }
    }
}

class StopRecorderModel : RecorderModel() {
    private val recorder = Recorder(Budget, WhenFull.Stop)

    override fun add(n: Int) = recorder.add(Nanos(n.toLong()), Tick(n))

    override fun kept(): List<Long> = recorder.recording().all.map { it.seq }

    @Validate
    fun theFirstFactsToldAreKept_andACutSaysTheRest() {
        val count = told.get()
        val seqs = kept()
        check(seqs == (0 until minOf(count, CAPACITY)).map { it.toLong() }) { "told $count, kept $seqs" }
        check((recorder.recording().handed !== Handed.Whole) == (count > CAPACITY)) { "told $count, cut ${recorder.recording().handed}" }
    }
}

/** The control: no look at the slot before storing. */
class UnguardedLatestModel : RecorderModel() {
    private val tail = AtomicInteger()
    private val slots = AtomicReferenceArray<Recorded<Observed>?>(CAPACITY)

    override fun add(n: Int) {
        val ticket = tail.getAndIncrement()
        slots.set(ticket % CAPACITY, Recorded<Observed>(ticket.toLong(), Nanos(n.toLong()), Tick(n)))
    }

    override fun kept(): List<Long> = (0 until CAPACITY).mapNotNull { slots.get(it)?.seq }.sorted()

    @Validate
    fun theLastFactsToldAreKept() {
        val count = told.get()
        val expected = (maxOf(0, count - CAPACITY) until count).map { it.toLong() }
        check(kept() == expected) { "told $count, kept ${kept()}, expected $expected" }
    }
}

private fun recorderOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .threads(3)
        .actorsPerThread(2)
        .actorsBefore(1)
        .actorsAfter(1)
        .iterations(50)
        .invocationsPerIteration(1000)
        .addCustomScenario {
            parallel {
                thread { actor(RecorderModel::record, 1) }
                thread {
                    actor(RecorderModel::record, 2)
                    actor(RecorderModel::record, 3)
                }
                thread {
                    actor(RecorderModel::record, 1)
                    actor(RecorderModel::read)
                }
            }
        }

class RecorderLincheckTest {
    @Test
    fun aLatestRecorderKeepsTheLastFactsWhoeverWrites() {
        recorderOptions().check(LatestRecorderModel::class.java)
    }

    @Test
    fun aStopRecorderKeepsTheFirstFactsWhoeverWrites() {
        recorderOptions().check(StopRecorderModel::class.java)
    }
}

class UnguardedRecorderLincheckTest {
    @Test
    fun aSlowWriterPuttingAnOldFactOverANewerOneIsCaught() {
        assertFailsWith<LincheckAssertionError> { recorderOptions().check(UnguardedLatestModel::class.java) }
    }
}
