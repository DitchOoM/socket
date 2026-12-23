package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.quic.quiche.LincheckBudget
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * [OwnerWord] as a connection uses it: a loop turn enters; callers, and the loop for a datagram that found a caller
 * inside, leave work in the inbox and enter when nobody is inside. The audit, after everything ran: nobody is inside,
 * no work is stranded, every item ran once, and two entrants were never inside together.
 */
abstract class OwnerWordModel(
    private val leaving: Leaving,
) {
    /** How a holder leaves when work arrived meanwhile. */
    enum class Leaving {
        /** It drains and tries again. */
        Drains,

        /** Wrong: it leaves the work, and tells nobody. */
        IgnoresWork,

        /** A caller at its bound: it leaves the work, then asks the loop for a serve, as a connection does. */
        HandsOver,

        /** Wrong: as [HandsOver], but it does not look again whether the connection was being ended as it left. */
        MissesTheEnd,

        /** Wrong: it asks first and leaves after, so the loop's serve may find it still inside. */
        AsksBeforeItLeaves,
    }

    /** Whether the loop is asked for a serve, once at a time, and the loop itself: it runs what it is asked for whenever it comes to it. */
    private val asked = AtomicInteger()

    /** Set once the loop ended the connection: it serves it no more, whoever asks. */
    private val ending = AtomicInteger()

    private val word = OwnerWord()
    private val pending = AtomicInteger()
    private val left = AtomicInteger()
    private val ran = AtomicInteger()
    private val inside = AtomicInteger()
    private val violations = AtomicInteger()

    @Operation
    fun loopTurn() = enterAndRun(LOOP)

    /** A datagram that finds a caller inside is copied into work: the loop leaves work like a caller does. */
    @Operation
    fun loopLeavesCopiedDatagram() = leaveWorkAs(LOOP)

    /** The loop ends the connection as it stops: its last work, which a caller inside runs. */
    @Operation(runOnce = true)
    fun loopEnds() {
        ending.set(1)
        leaveWorkAs(LOOP)
    }

    @Operation
    fun callerOne() = leaveWorkAs(CALLER_ONE)

    @Operation
    fun callerTwo() = leaveWorkAs(CALLER_TWO)

    /** After every thread has finished. */
    @Validate
    fun validate() {
        check(violations.get() == 0 && word.owner() is Owner.Free && pending.get() == 0 && ran.get() == left.get())
    }

    private fun leaveWorkAs(me: Entrant) {
        left.incrementAndGet()
        pending.incrementAndGet()
        when (word.leaveWork()) {
            WorkLeft.ForHolder -> Unit
            WorkLeft.NobodyInside -> enterAndRun(me)
        }
    }

    /** Asks for the loop's serve unless one is asked for: the loop runs in the model on whichever thread gets there. */
    private fun askTheLoop() {
        if (ending.get() == 0 && asked.compareAndSet(0, 1)) served()
    }

    /** The loop's pass: it is not asked any more from here, then enters. */
    private fun served() {
        asked.set(0)
        enterAndRun(LOOP)
    }

    private fun enterAndRun(me: Entrant) {
        when (word.tryEnter(me)) {
            Entry.Busy -> Unit
            Entry.Entered -> runInside(me)
        }
    }

    private fun runInside(me: Entrant) {
        while (true) {
            if (inside.incrementAndGet() != 1) violations.incrementAndGet()
            ran.addAndGet(pending.getAndSet(0))
            inside.decrementAndGet()
            if (word.tryLeave(me) === Leave.Left) return
            if (me == LOOP) continue
            when (leaving) {
                Leaving.Drains -> Unit
                Leaving.IgnoresWork -> return word.leaveWithWork()
                Leaving.HandsOver -> {
                    if (ending.get() == 1) continue
                    word.leaveWithWork()
                    if (ending.get() == 1 && word.tryEnter(me) === Entry.Entered) continue
                    return askTheLoop()
                }
                Leaving.MissesTheEnd -> {
                    if (ending.get() == 1) continue
                    word.leaveWithWork()
                    return askTheLoop()
                }
                Leaving.AsksBeforeItLeaves -> {
                    askTheLoop()
                    return word.leaveWithWork()
                }
            }
        }
    }

    protected fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .sequentialSpecification(OwnerWordSpec::class.java)
            .threads(3)
            .actorsPerThread(2)
            .actorsBefore(0)
            .actorsAfter(0)
            // A caller inside, work from another as it leaves, and the end as it is out: three threads in one order, so it is always tried.
            .addCustomScenario {
                parallel {
                    thread { actor(::callerOne) }
                    thread { actor(::callerTwo) }
                    thread { actor(::loopEnds) }
                }
            }
            .iterations(LincheckBudget.scaled(30))
            .invocationsPerIteration(LincheckBudget.scaled(3_000))

    private companion object {
        val LOOP = Entrant.loopTurn(loop = 1, generation = 1)
        val CALLER_ONE = Entrant.caller(1)
        val CALLER_TWO = Entrant.caller(2)
    }
}

class OwnerWordLincheckTest : OwnerWordModel(Leaving.Drains) {
    @Test
    fun oneEntrantAtATimeAndNoWorkIsStranded() {
        options().check(this::class)
    }
}

/** The control: a holder that leaves without draining work that arrived. The model must catch it. */
class OwnerWordLeavingWorkBehindLincheckTest : OwnerWordModel(Leaving.IgnoresWork) {
    @Test
    fun theModelCatchesAHolderThatLeavesWorkBehind() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

/** A caller at its bound leaves work behind and the loop is asked after: nothing is stranded. */
class OwnerWordHandingOverLincheckTest : OwnerWordModel(Leaving.HandsOver) {
    @Test
    fun workLeftAtTheBoundIsServedByTheLoop() {
        options().check(this::class)
    }
}

/** The control: a caller leaves as the loop ends the connection, each leaving the last work to the other. */
class OwnerWordMissingTheEndLincheckTest : OwnerWordModel(Leaving.MissesTheEnd) {
    @Test
    fun theModelCatchesAnEndNobodyRuns() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

/** The control: the loop is asked while the caller is still inside, finds it there, and nobody comes back. */
class OwnerWordAskingTooEarlyLincheckTest : OwnerWordModel(Leaving.AsksBeforeItLeaves) {
    @Test
    fun theModelCatchesAServeAskedForBeforeTheCallerLeft() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

class OwnerWordSpec {
    fun loopEnds() = Unit

    fun loopTurn() = Unit

    fun loopLeavesCopiedDatagram() = Unit

    fun callerOne() = Unit

    fun callerTwo() = Unit
}
