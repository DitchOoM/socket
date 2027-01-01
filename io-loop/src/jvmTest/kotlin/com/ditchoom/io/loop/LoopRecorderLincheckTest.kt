package com.ditchoom.io.loop

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * The recorder's ring model checked: a reader copies an entry while the loop laps it, in every interleaving. What it takes for a step is one:
 * the words belong together. The ring has two entries, so two steps lap it. A control MUST fail: [LooksAtTheNumberOnce] copies without looking
 * at the entry's number a second time and shows one step's words as another's.
 */
abstract class StepRingModel {
    private val store = StepStore(ENTRIES)
    private var next = 0L

    protected fun numberNow(entry: Int): Long = store.numberAfter(entry)

    protected abstract fun whole(
        before: Long,
        entry: Int,
    ): Boolean

    /** The loop's thread: every word of step n is n. */
    @Operation(nonParallelGroup = "loop")
    fun step() {
        val number = ++next
        store.write(((number - 1) % ENTRIES).toInt(), number, number, number, number, number)
    }

    /** Words that were taken for one step and are not, or nothing. */
    @Operation
    fun read(): String {
        val out = LongArray(STEP_WORDS - 1)
        for (entry in 0 until ENTRIES) {
            val before = store.copy(entry, out)
            if (before <= 0 || !whole(before, entry)) continue
            check(out.all { it == before }) { "step $before was shown with the words ${out.toList()}" }
        }
        return ""
    }

    private companion object {
        const val ENTRIES = 2
    }
}

class StepRingHonestModel : StepRingModel() {
    override fun whole(
        before: Long,
        entry: Int,
    ) = numberNow(entry) == before
}

class LooksAtTheNumberOnce : StepRingModel() {
    override fun whole(
        before: Long,
        entry: Int,
    ) = true
}

class LoopRecorderLincheckTest {
    private fun options() =
        ModelCheckingOptions()
            .iterations(20)
            .invocationsPerIteration(2_000)
            .threads(2)
            .actorsPerThread(3)
            .actorsBefore(2)
            .actorsAfter(0)

    @Test
    fun aStepIsNeverShownWithAnothersWords() = options().check(StepRingHonestModel::class)

    @Test
    fun theControlThatLooksOnceIsFound() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(LooksAtTheNumberOnce::class) }
        assertContains(found.message.orEmpty(), "was shown with the words")
    }
}
