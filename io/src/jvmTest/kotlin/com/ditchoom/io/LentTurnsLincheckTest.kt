package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import kotlinx.coroutines.Job
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * Three that want one turn of [LentTurns], one of whom may stop waiting: never two at a time, and the turn is free once nobody has it or waits.
 *
 * [GivesTheTurnTooEarlyModel] and [ForgetsTheTurnModel] are the controls: one does its step after it gave the turn up, one that was called
 * off as it had the turn keeps it. Both must fail.
 */
abstract class OneTurnModel {
    private val turns = LentTurns()
    private val inside = AtomicInteger()
    private val together = AtomicInteger()
    private val settled = AtomicInteger()
    private val asked = AtomicInteger()
    private val caller = Job()

    protected abstract fun step(
        stopped: Boolean,
        work: () -> Unit,
        give: () -> Unit,
    )

    @Operation
    fun waits() = running(Job())

    @Operation(runOnce = true)
    fun waitsUntilCalledOff() = running(caller)

    @Operation(runOnce = true)
    fun callOff() = caller.cancel()

    @Operation
    fun takesWhatIsFree() {
        if (turns.tryTake(Place.Step)) step(stopped = false, ::work, { turns.give(Place.Step) })
    }

    private fun work() {
        if (inside.incrementAndGet() > 1) together.incrementAndGet()
        inside.decrementAndGet()
    }

    private suspend fun waitsAndWorks(job: Job) {
        turns.take(Place.Step)
        step(job.isCancelled, ::work, { turns.give(Place.Step) })
    }

    private fun running(job: Job) {
        asked.incrementAndGet()
        val block: suspend () -> Unit = { waitsAndWorks(job) }
        block.startCoroutine(
            object : Continuation<Unit> {
                override val context: CoroutineContext get() = job

                override fun resumeWith(result: Result<Unit>) {
                    settled.incrementAndGet()
                }
            },
        )
    }

    @Validate
    fun oneAtATimeAndNoneLost() {
        check(together.get() == 0) { "two had the turn at once" }
        check(settled.get() == asked.get()) { "one waits for a turn that nobody has" }
        check(turns.tryTake(Place.Step)) { "nobody has the turn, and it is not free" }
        turns.give(Place.Step)
        check(turns.isNobodys) { "something is left of who was there" }
    }
}

class RealOneTurnModel : OneTurnModel() {
    override fun step(
        stopped: Boolean,
        work: () -> Unit,
        give: () -> Unit,
    ) {
        work()
        give()
    }
}

class GivesTheTurnTooEarlyModel : OneTurnModel() {
    override fun step(
        stopped: Boolean,
        work: () -> Unit,
        give: () -> Unit,
    ) {
        give()
        work()
    }
}

class ForgetsTheTurnModel : OneTurnModel() {
    override fun step(
        stopped: Boolean,
        work: () -> Unit,
        give: () -> Unit,
    ) {
        work()
        if (!stopped) give()
    }
}

private fun oneTurn(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(10_000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(OneTurnModel::waits)
                    actor(OneTurnModel::takesWhatIsFree)
                }
                thread { actor(OneTurnModel::waitsUntilCalledOff) }
                thread { actor(OneTurnModel::callOff) }
            }
        }.addCustomScenario {
            parallel {
                thread { actor(OneTurnModel::waits) }
                thread { actor(OneTurnModel::waits) }
                thread { actor(OneTurnModel::waitsUntilCalledOff) }
            }
        }

/** The turns of a writer and of those that give up, as the model asks for them: what a turn was taken from is given back to that. */
interface TurnsOfAModel {
    suspend fun take(place: Boolean): Any

    fun give(
        from: Any,
        place: Boolean,
    )

    fun ask()

    /** How many asks were taken. */
    fun takeAsks(): Int

    val isNobodys: Boolean
}

private fun placeOf(cuts: Boolean) = if (cuts) Place.Cuts else Place.Step

private fun anAsk() = LetGoAsk.Wanted(BufferFactory.managed().allocate(1.bytes))

private fun LentTurns.asksTaken(): Int {
    var n = 0
    eachAsk { n++ }
    return n
}

class RealTurns : TurnsOfAModel {
    private val turns = LentTurns()

    override suspend fun take(place: Boolean): Any = turns.take(placeOf(place))

    override fun give(
        from: Any,
        place: Boolean,
    ) = turns.give(placeOf(place))

    override fun ask() = turns.ask(anAsk())

    override fun takeAsks(): Int = turns.asksTaken()

    override val isNobodys: Boolean get() = turns.isNobodys
}

/**
 * A control. The state lives in an object of its own that the first to give up makes, and that is dropped with the last of them gone.
 * [writerSaysSo] false: the writer finds nobody and goes in without a word, so the object that is made does not know of it. [dropsInTwo]
 * true: whether anybody is left is looked at first and the object dropped after, so one that came between has a turn of an object
 * that nobody else sees.
 */
class TurnsOfTwoObjects(
    private val writerSaysSo: Boolean,
    private val dropsInTwo: Boolean,
) : TurnsOfAModel {
    private val made = AtomicReference<Box?>(null)

    private class Box {
        val turns = LentTurns()
    }

    private fun box(): Box {
        while (true) {
            made.get()?.let { return it }
            val new = Box()
            if (made.compareAndSet(null, new)) return new
        }
    }

    override suspend fun take(place: Boolean): Any {
        if (!writerSaysSo && made.get() == null) return Unit
        return box().also { it.turns.take(placeOf(place)) }
    }

    override fun give(
        from: Any,
        place: Boolean,
    ) {
        if (from !is Box) return
        from.turns.give(placeOf(place))
        if (dropsInTwo && from.turns.isNobodys) made.compareAndSet(from, null)
    }

    override fun ask() = box().turns.ask(anAsk())

    override fun takeAsks(): Int = made.get()?.turns?.asksTaken() ?: 0

    override val isNobodys: Boolean get() = made.get()?.turns?.isNobodys ?: true
}

/**
 * A writer that cuts and reads, and two that give up one after the other or at once: the first makes the state, the last leaves none, and a
 * new one may come as the last goes. Nobody reads what another copies, no ask is lost, and nothing is left at the end.
 */
abstract class LentTurnsModel(
    private val turns: TurnsOfAModel,
) {
    private val inside = List(2) { AtomicInteger() }
    private val together = AtomicInteger()
    private val began = AtomicInteger()
    private val ended = AtomicInteger()
    private val asked = AtomicInteger()
    private val seen = AtomicInteger()

    @Operation(nonParallelGroup = "writer")
    fun writes() =
        running {
            inTurn(CUTS) { }
            inTurn(STEP) { }
        }

    @Operation
    fun givesUp() {
        turns.ask()
        asked.incrementAndGet()
        seen.addAndGet(turns.takeAsks())
        running { inTurn(CUTS) { inTurn(STEP) { } } }
    }

    private suspend fun inTurn(
        place: Boolean,
        within: suspend () -> Unit,
    ) {
        val from = turns.take(place)
        val here = inside[if (place) 0 else 1]
        if (here.incrementAndGet() > 1) together.incrementAndGet()
        within()
        here.decrementAndGet()
        turns.give(from, place)
    }

    private fun running(block: suspend () -> Unit) {
        began.incrementAndGet()
        block.startCoroutine(
            object : Continuation<Unit> {
                override val context: CoroutineContext get() = EmptyCoroutineContext

                override fun resumeWith(result: Result<Unit>) {
                    result.getOrThrow()
                    ended.incrementAndGet()
                }
            },
        )
    }

    @Validate
    fun oneAtATimeAndNothingLeft() {
        seen.addAndGet(turns.takeAsks())
        check(together.get() == 0) { "two were in one place at once" }
        check(ended.get() == began.get()) { "one waits for a turn that nobody has" }
        check(seen.get() == asked.get()) { "${asked.get()} asked, ${seen.get()} were seen" }
        check(turns.isNobodys) { "something is left of who was there" }
    }

    private companion object {
        const val CUTS = true
        const val STEP = false
    }
}

class OneWordModel : LentTurnsModel(RealTurns())

class MadeWithoutTheWriterModel : LentTurnsModel(TurnsOfTwoObjects(writerSaysSo = false, dropsInTwo = false))

class DroppedInTwoStepsModel : LentTurnsModel(TurnsOfTwoObjects(writerSaysSo = true, dropsInTwo = true))

private fun meeting(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(10_000)
        .addCustomScenario {
            parallel {
                thread { actor(LentTurnsModel::writes) }
                thread { actor(LentTurnsModel::givesUp) }
            }
        }.addCustomScenario {
            parallel {
                thread {
                    actor(LentTurnsModel::writes)
                    actor(LentTurnsModel::writes)
                }
                thread { actor(LentTurnsModel::givesUp) }
                thread { actor(LentTurnsModel::givesUp) }
            }
        }

class LentTurnsLincheckTest {
    @Test
    fun oneHasTheTurnAndACalledOffWaiterLosesItToNobody() = oneTurn().check(RealOneTurnModel::class.java)

    @Test
    fun aStepAfterTheTurnWasGivenUpIsCaught() {
        assertFailsWith<LincheckAssertionError> { oneTurn().check(GivesTheTurnTooEarlyModel::class.java) }.let { }
    }

    @Test
    fun aTurnThatIsKeptByOneThatWasCalledOffIsCaught() {
        assertFailsWith<LincheckAssertionError> { oneTurn().check(ForgetsTheTurnModel::class.java) }.let { }
    }

    @Test
    fun theStateIsMadeByTheFirstAndGoneWithTheLast() = meeting().check(OneWordModel::class.java)

    @Test
    fun aStateMadeWithoutTheWriterThatIsInIsCaught() {
        assertFailsWith<LincheckAssertionError> { meeting().check(MadeWithoutTheWriterModel::class.java) }.let { }
    }

    @Test
    fun aStateDroppedAsANewOneComesIsCaught() {
        assertFailsWith<LincheckAssertionError> { meeting().check(DroppedInTwoStepsModel::class.java) }.let { }
    }
}
