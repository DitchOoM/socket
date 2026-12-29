package com.ditchoom.quic.quiche.core.observe

import com.ditchoom.quic.quiche.LincheckBudget
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * Two threads record stages on a trail of one record, so that one laps the other, and a third reads, over the real [OpTrail]. In every order a
 * record read is one that was written, whole, and once both are done a read comes to the end of what was claimed.
 *
 * [HeaderLastModel] is the control: a slot whose number is written last, whoever writes beside it. It must fail.
 */
abstract class OpTrailModel {
    private val wrong = ConcurrentLinkedQueue<String>()

    /** Records a stage whose every word says [of]. */
    protected abstract fun record(of: Long)

    /** The records there are, each as its words, and how far the read came. */
    protected abstract fun read(each: (List<Long>) -> Unit): Long

    protected abstract fun claimed(): Long

    private fun look(): Long = read { words -> if (words.toSet().size != 1) wrong.add("a record of two writers: $words") }

    @Operation(runOnce = true)
    fun oneRecords() = record(1L)

    @Operation(runOnce = true)
    fun anotherRecords() = record(2L)

    @Operation(runOnce = true)
    fun somebodyReads() = look().let { }

    @Validate
    fun everyRecordIsWholeAndNoneHoldsTheNextBack() {
        val upTo = look()
        check(wrong.isEmpty()) { "a lapped writer spoiled the trail: ${wrong.joinToString()}" }
        check(upTo == claimed()) { "a lapped writer spoiled the trail: a read stops at $upTo of ${claimed()}" }
    }
}

class RealOpTrailModel : OpTrailModel() {
    private val trail = OpTrail(1)
    private val mark = trail.mark(OpKind.Read)

    override fun record(of: Long) = trail.put(trail.claim(), of, FlightKind.OpPark, mark, 0, of, of)

    override fun read(each: (List<Long>) -> Unit): Long {
        val into = ArrayList<OpRecord>()
        val upTo = trail.read(0L, into)
        for (one in into) each(listOf(one.nanos, one.stream, (one.stage as OpStage.Parked).boundNanos))
        return upTo
    }

    override fun claimed(): Long = trail.written()
}

class HeaderLastModel : OpTrailModel() {
    private val claims = AtomicLong()
    private val words = AtomicLongArray(3)

    override fun record(of: Long) {
        val n = claims.getAndIncrement()
        words.set(0, 0L)
        words.set(1, of)
        words.set(2, of)
        words.set(0, n + 1)
    }

    override fun read(each: (List<Long>) -> Unit): Long {
        val until = claims.get()
        val n = until - 1
        if (n < 0) return until
        if (words.get(0) != n + 1) return n
        val read = listOf(words.get(1), words.get(2))
        if (words.get(0) == n + 1) each(read)
        return until
    }

    override fun claimed(): Long = claims.get()
}

private fun options(readers: Int) =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(LincheckBudget.scaled(5_000))
        .addCustomScenario {
            parallel {
                thread { actor(OpTrailModel::oneRecords) }
                thread { actor(OpTrailModel::anotherRecords) }
                repeat(readers) { thread { actor(OpTrailModel::somebodyReads) } }
            }
        }

class OpTrailLincheckTest {
    @Test
    fun aRecordIsOneWritersAlsoWhenTheOtherLapsIt() = options(readers = 1).check(RealOpTrailModel::class.java)

    @Test
    fun aWriterThatWasLappedHoldsNothingBack() = options(readers = 0).check(RealOpTrailModel::class.java)
}

class HeaderLastLincheckTest {
    @Test
    fun aSlotThatTwoWriteIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options(readers = 1).check(HeaderLastModel::class.java) }
        assertContains(found.stackTraceToString(), "a lapped writer spoiled the trail")
    }
}
