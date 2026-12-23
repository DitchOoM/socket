package com.ditchoom.io

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * One start, one cancel of its scope and the dispatcher's thread that runs it, model checked in every order: once the work was started and
 * the dispatcher has run what it was given, the end was said once.
 */
internal open class StartOwedModel {
    /** Holds the one task given to it until [turn] runs it. */
    private class OneTask : CoroutineDispatcher() {
        private val task = AtomicReference<Runnable?>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = task.set(block)

        fun turn() {
            task.getAndSet(null)?.run()
        }
    }

    private val lane = OneTask()
    private val parent = Job()
    protected val scope = CoroutineScope(parent + lane)
    protected val ends = AtomicInteger(0)

    @Volatile
    private var started = false

    protected open fun begin() {
        scope.startOwed(begins = Begins.WhileActive, work = { }) { ends.incrementAndGet() }.let { }
    }

    @Operation
    fun start() {
        begin()
        started = true
    }

    @Operation
    fun cancel() {
        parent.cancel()
    }

    @Operation
    fun turn() = lane.turn()

    @Validate
    fun validate() {
        if (!started) return
        lane.turn()
        check(ends.get() == 1) { "the end was said ${ends.get()} times" }
    }
}

/** Control: a plain launch and its `finally`, which a cancel before the first dispatch never runs. */
internal class LaunchWithFinallyModel : StartOwedModel() {
    override fun begin() {
        scope
            .launch {
                try {
                    Unit
                } finally {
                    ends.incrementAndGet()
                }
            }.let { }
    }
}

private fun startOptions(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(5000)
        .addCustomScenario {
            parallel {
                thread { actor(StartOwedModel::start) }
                thread { actor(StartOwedModel::cancel) }
                thread { actor(StartOwedModel::turn) }
            }
        }

class StartOwedLincheckTest {
    @Test
    fun inEveryOrderOneEndIsSaid() {
        startOptions().check(StartOwedModel::class.java)
    }

    @Test
    fun aPlainLaunchSaysNoneInOneOrder() {
        assertFailsWith<LincheckAssertionError> { startOptions().check(LaunchWithFinallyModel::class.java) }
    }
}
