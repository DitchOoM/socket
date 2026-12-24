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
 * [OwnerWord] as a connection's release uses it: the loop lets go of the connection, and whoever is inside last frees it. A serve the
 * loop was asked for before may still run after, and nothing serves the connection past that. The audit, after everything ran: a
 * connection let go of was freed once.
 */
abstract class OwnerWordReleaseModel(
    private val late: LateServe,
) {
    /** What the loop does as it enters a connection it has let go of. */
    enum class LateServe {
        /** It frees the connection. */
        Frees,

        /** Wrong: it stays inside for a pass that never comes. */
        Stays,
    }

    private val word = OwnerWord()
    private val asked = AtomicInteger()
    private val freed = AtomicInteger()

    /** The loop's own: whether it is inside. */
    private var inside = false

    /** The serve the loop was asked for. */
    @Operation(nonParallelGroup = "loop")
    fun loopServes() {
        if (!inside) inside = word.tryEnter(LOOP) === Entry.Entered
        if (!inside) return
        if (asked.get() == 0) {
            // Still routed: its pass serves the connection and leaves it.
            while (word.tryLeave(LOOP) !== Leave.Left) Unit
            inside = false
            return freeWhenNobodyInside()
        }
        when (late) {
            LateServe.Frees -> {
                inside = false
                freed.incrementAndGet()
            }
            LateServe.Stays -> Unit
        }
    }

    @Operation(nonParallelGroup = "loop", runOnce = true)
    fun loopLetsGo() {
        asked.set(1)
        freeWhenNobodyInside()
    }

    @Operation
    fun callerOne() = enterAndLeave(CALLER_ONE)

    @Operation
    fun callerTwo() = enterAndLeave(CALLER_TWO)

    @Validate
    fun validate() {
        check(freed.get() == asked.get()) { "let go of ${asked.get()} times, freed ${freed.get()} times" }
    }

    private fun enterAndLeave(me: Entrant) {
        if (word.tryEnter(me) === Entry.Busy) return
        while (word.tryLeave(me) !== Leave.Left) Unit
        freeWhenNobodyInside()
    }

    /** Enters for good. */
    private fun freeWhenNobodyInside() {
        if (asked.get() == 1 && word.tryEnter(LOOP) === Entry.Entered) freed.incrementAndGet()
    }

    protected fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .sequentialSpecification(OwnerWordReleaseSpec::class.java)
            .threads(3)
            .actorsPerThread(2)
            .actorsBefore(0)
            .actorsAfter(0)
            // A caller inside as the loop lets go, and out as the loop's last serve runs: always tried.
            .addCustomScenario {
                parallel {
                    thread { actor(::callerOne) }
                    thread {
                        actor(::loopLetsGo)
                        actor(::loopServes)
                    }
                }
            }.iterations(LincheckBudget.scaled(30))
            .invocationsPerIteration(LincheckBudget.scaled(3_000))

    private companion object {
        val LOOP = Entrant.loopTurn(loop = 1, generation = 1)
        val CALLER_ONE = Entrant.caller(1)
        val CALLER_TWO = Entrant.caller(2)
    }
}

class OwnerWordReleaseLincheckTest : OwnerWordReleaseModel(LateServe.Frees) {
    @Test
    fun aConnectionLetGoOfIsFreedOnce() {
        options().check(this::class)
    }
}

/** The control: the loop's late serve enters between the caller's leave and its free, and stays. */
class OwnerWordLateServeStaysLincheckTest : OwnerWordReleaseModel(LateServe.Stays) {
    @Test
    fun theModelCatchesALateServeThatKeepsTheConnection() {
        assertFailsWith<LincheckAssertionError> { options().check(this::class) }
    }
}

class OwnerWordReleaseSpec {
    fun loopServes() = Unit

    fun loopLetsGo() = Unit

    fun callerOne() = Unit

    fun callerTwo() = Unit
}
