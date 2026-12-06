package com.ditchoom.socket.loop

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
 * [ReadinessWait] model checked as [ReadinessSeat] drives it: one caller waits (and sometimes gives up, as a timeout
 * does), the loop runs the queued arm task or, with interest armed, finds the channel ready, and a close shuts the side
 * from a third thread. The channel is always ready once interest is armed, so every lost wakeup shows. [Validate]
 * checks, once the loop has run everything owed: the arm task was never queued twice, no waiter was woken twice, and
 * no waiter is left waiting with neither interest armed nor an arm queued (stranded).
 *
 * [ArmsEveryWait] is the control: a seat that asks for interest on every wait, also after an abandoned one. It MUST
 * fail (the arm task queued twice); if it passes, this check no longer reaches the abandon-and-wait-again path.
 */
abstract class ReadinessWaitModel {
    private val woken = AtomicIntegerArray(WAITERS)
    private val wokenTwice = AtomicInteger()
    private val queued = AtomicInteger()
    private val doubleQueued = AtomicInteger()
    private val nextWaiter = AtomicInteger()

    /** Loop thread only: whether this side's interest is armed. */
    private var interest = false

    private val side =
        ReadinessWait<Int> { waiter, _ ->
            if (woken.incrementAndGet(waiter) != 1) wokenTwice.incrementAndGet()
        }

    protected abstract fun armsEveryWait(): Boolean

    private fun queueArm() {
        if (queued.incrementAndGet() != 1) doubleQueued.incrementAndGet()
    }

    private fun begin(): Int {
        val waiter = nextWaiter.getAndIncrement()
        when (side.begin(waiter)) {
            Began.MustArm -> queueArm()
            Began.Armed -> if (armsEveryWait()) queueArm()
            Began.Shut, Began.Busy -> Unit
        }
        return waiter
    }

    @Operation(nonParallelGroup = CALLER)
    fun waitForReady() {
        if (side.now is WaitState.Waiting) return
        begin()
    }

    @Operation(nonParallelGroup = CALLER)
    fun waitThenGiveUp() {
        if (side.now is WaitState.Waiting) return
        side.abandon(begin())
    }

    @Operation(nonParallelGroup = LOOP)
    fun loopTurn() {
        if (queued.get() > 0) {
            queued.decrementAndGet()
            interest = true
        } else if (interest) {
            interest = false
            side.ready()
        }
    }

    @Operation(nonParallelGroup = CLOSER)
    fun close() = side.shut()

    @Operation(nonParallelGroup = LOOP)
    fun finish() {
        repeat(8) { loopTurn() }
        finished = true
    }

    @Volatile
    private var finished = false

    @Validate
    fun nothingQueuedTwiceWokenTwiceOrStranded() {
        check(doubleQueued.get() == 0) { "the arm task was queued while already queued" }
        check(wokenTwice.get() == 0) { "a waiter was woken twice" }
        if (!finished) return
        val now = side.now
        check(!(now is WaitState.Waiting && !interest && queued.get() == 0)) {
            "waiter ${(now as WaitState.Waiting).waiter} stranded: no interest armed and no arm queued"
        }
        check(now !is WaitState.Waiting) { "a waiter still waits on a channel that is ready: stranded" }
    }

    companion object {
        const val WAITERS = 16
    }
}

private const val CALLER = "caller"
private const val LOOP = "loop"
private const val CLOSER = "closer"

class ReadinessWaitHonestModel : ReadinessWaitModel() {
    override fun armsEveryWait() = false
}

class ArmsEveryWait : ReadinessWaitModel() {
    override fun armsEveryWait() = true
}

private fun options(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(5000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(ReadinessWaitModel::waitThenGiveUp)
                    actor(ReadinessWaitModel::waitForReady)
                }
                thread {
                    actor(ReadinessWaitModel::loopTurn)
                    actor(ReadinessWaitModel::loopTurn)
                }
            }
            post { actor(ReadinessWaitModel::finish) }
        }.addCustomScenario {
            parallel {
                thread {
                    actor(ReadinessWaitModel::waitForReady)
                    actor(ReadinessWaitModel::waitThenGiveUp)
                    actor(ReadinessWaitModel::waitForReady)
                }
                thread {
                    actor(ReadinessWaitModel::loopTurn)
                    actor(ReadinessWaitModel::loopTurn)
                    actor(ReadinessWaitModel::loopTurn)
                }
                thread { actor(ReadinessWaitModel::close) }
            }
            post { actor(ReadinessWaitModel::finish) }
        }.addCustomScenario {
            parallel {
                thread {
                    actor(ReadinessWaitModel::waitThenGiveUp)
                    actor(ReadinessWaitModel::waitThenGiveUp)
                    actor(ReadinessWaitModel::waitForReady)
                }
                thread {
                    actor(ReadinessWaitModel::loopTurn)
                    actor(ReadinessWaitModel::loopTurn)
                }
            }
            post { actor(ReadinessWaitModel::finish) }
        }

class ReadinessWaitLincheckTest {
    @Test
    fun waitsGiveUpsReadinessAndCloseQueueNothingTwiceAndStrandNoWaiter() {
        options().check(ReadinessWaitHonestModel::class.java)
    }

    @Test
    fun armingAgainAfterAnAbandonedWaitQueuesTheTaskTwice() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(ArmsEveryWait::class.java) }
        assertContains(failure.message.orEmpty(), "queued while already queued")
    }
}
