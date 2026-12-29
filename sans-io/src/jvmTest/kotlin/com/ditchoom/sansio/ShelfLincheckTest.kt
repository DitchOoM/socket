package com.ditchoom.sansio

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * A store answers two appends, one of them twice, while the lane looks at what was touched, over the real [Shelf]. In every order one answer to
 * each append counts, and the lane is told of it once.
 *
 * [MarksBeforeItSettlesModel] is the control: a slot marked for the lane before its answer stands there. It must fail.
 */
abstract class ShelfModel {
    private val counted = AtomicIntegerArray(SLOTS)
    private val told = AtomicIntegerArray(SLOTS)

    /** The store's answer for the append in [slot]; whether it is the one that counts. */
    protected abstract fun settle(slot: Int): Boolean

    /** The lane looks: [each] slot whose append is settled and was not told of. */
    protected abstract fun look(each: (slot: Int) -> Unit)

    private fun answer(slot: Int) {
        if (settle(slot)) counted.incrementAndGet(slot)
    }

    @Operation
    fun theFirstIsAnswered() = answer(0)

    @Operation
    fun theSecondIsAnswered() = answer(1)

    @Operation(nonParallelGroup = "lane")
    fun theLaneLooks() = look { told.incrementAndGet(it) }

    @Validate
    fun theLaneIsToldOfEachOnce() {
        theLaneLooks()
        for (slot in 0 until SLOTS) {
            check(counted.get(slot) == 1) { "${counted.get(slot)} answers count for append $slot" }
            check(told.get(slot) == 1) { "the lane was told of append $slot ${told.get(slot)} times" }
        }
    }

    protected companion object {
        const val SLOTS = 2
    }
}

class RealShelfModel : ShelfModel() {
    private val shelf = Shelf(SLOTS)
    private val places = List(SLOTS) { shelf.open(it) }

    override fun settle(slot: Int): Boolean = shelf.settle(places[slot], Settlement.Done) == Settle.Settled

    override fun look(each: (slot: Int) -> Unit) = shelf.takeTouched { if (shelf.takeSettled(it) == Settlement.Done) each(it) }
}

class MarksBeforeItSettlesModel : ShelfModel() {
    private val state = AtomicIntegerArray(SLOTS)
    private val touched = AtomicInteger()

    override fun settle(slot: Int): Boolean {
        touched.updateAndGet { it or (1 shl slot) }
        return state.compareAndSet(slot, 0, 1)
    }

    override fun look(each: (slot: Int) -> Unit) {
        val seen = touched.getAndSet(0)
        for (slot in 0 until SLOTS) if (seen and (1 shl slot) != 0 && state.compareAndSet(slot, 1, 2)) each(slot)
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(3_000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(ShelfModel::theFirstIsAnswered)
                    actor(ShelfModel::theSecondIsAnswered)
                }
                thread { actor(ShelfModel::theFirstIsAnswered) }
                thread { actor(ShelfModel::theLaneLooks) }
            }
        }

class ShelfLincheckTest {
    @Test
    fun theLaneIsToldOfEachAppendOnce() = options().check(RealShelfModel::class.java)
}

class MarksBeforeItSettlesLincheckTest {
    @Test
    fun aMarkBeforeTheAnswerIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(MarksBeforeItSettlesModel::class.java) }
        assertContains(found.stackTraceToString(), "the lane was told of append")
    }
}
