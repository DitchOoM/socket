package com.ditchoom.tcp

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * A listener's "ready", its failure and the limit of its start come at once, over the real [ListenerPhase] as the Apple listener asks it. In every
 * order one of them ends the start, and a listener that listened is told to listen first and to have ended after that, each once.
 *
 * [ToldAsItComesModel] is the control: each state is told by whoever saw it, when it saw it. It must fail.
 */
abstract class ListenerPhaseModel {
    protected val told = ConcurrentLinkedQueue<String>()

    protected abstract fun ready()

    protected abstract fun failed()

    protected abstract fun limit()

    @Operation(runOnce = true)
    fun itIsReady() = ready()

    @Operation(runOnce = true)
    fun itFails() = failed()

    @Operation(runOnce = true)
    fun theLimitComes() = limit()

    @Validate
    fun theStoryIsInOrder() {
        val story = told.toList()
        check(story == listOf("listens", "ended") || story == listOf("refused")) { "the listener's story is told as $story" }
    }
}

class RealListenerPhaseModel : ListenerPhaseModel() {
    private val phase = ListenerPhase()

    override fun ready() {
        if (!phase.listens()) return
        told.add("listens")
        if (phase.endedInTelling()) told.add("ended")
    }

    override fun failed() =
        when (phase.ends()) {
            ListenerPhase.Ending.Refusal -> told.add("refused").let { }
            ListenerPhase.Ending.News -> told.add("ended").let { }
            ListenerPhase.Ending.Known -> Unit
        }

    override fun limit() {
        if (phase.refused()) told.add("refused")
    }
}

class ToldAsItComesModel : ListenerPhaseModel() {
    private val start = AtomicInteger()

    override fun ready() {
        if (start.compareAndSet(0, 1)) told.add("listens")
    }

    override fun failed() {
        if (start.compareAndSet(0, 2)) {
            told.add("refused")
        } else if (start.get() == 1) {
            told.add("ended")
        }
    }

    override fun limit() {
        if (start.compareAndSet(0, 2)) told.add("refused")
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(3_000)
        .addCustomScenario {
            parallel {
                thread { actor(ListenerPhaseModel::itIsReady) }
                thread { actor(ListenerPhaseModel::itFails) }
                thread { actor(ListenerPhaseModel::theLimitComes) }
            }
        }

class ListenerPhaseLincheckTest {
    @Test
    fun aListenerIsToldToListenBeforeItIsToldToHaveEnded() = options().check(RealListenerPhaseModel::class.java)
}

class ToldAsItComesLincheckTest {
    @Test
    fun anEndToldBeforeTheStartIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(ToldAsItComesModel::class.java) }
        assertContains(found.stackTraceToString(), "the listener's story is told as [ended, listens]")
    }
}
