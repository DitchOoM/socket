package com.ditchoom.io.loop

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicReference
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
 * Three controls MUST fail, one per check; if one passes, that check no longer reaches what it guards: [ArmsEveryWait]
 * (a seat that asks for interest on every wait, also after an abandoned one: queued twice), [ReadyLeavesAbandoned] (a
 * ready that leaves an abandoned side as it was while the loop drops interest: stranded) and [ShutReadsThenSets] (a
 * shut that reads, then sets, racing the loop's wake: woken twice).
 */
abstract class ReadinessWaitModel {
    private val woken = AtomicIntegerArray(WAITERS)
    private val wokenTwice = AtomicInteger()
    private val queued = AtomicInteger()
    private val doubleQueued = AtomicInteger()
    private val nextWaiter = AtomicInteger()

    /** Loop thread only: whether this side's interest is armed. */
    private var interest = false

    private val side: Side =
        side { waiter, _ ->
            if (woken.incrementAndGet(waiter) != 1) wokenTwice.incrementAndGet()
        }

    protected abstract fun armsEveryWait(): Boolean

    /** Whether the channel is reported once for what arrives, so the interest stays after a waiter was told. */
    protected open fun toldOfArrivals(): Boolean = false

    /** The cell under check: [ReadinessWait], or a control's broken copy. */
    internal open fun side(wake: (Int, Readiness) -> Unit): Side = Real(ReadinessWait(wake))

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
            if (toldOfArrivals()) {
                if (side.arrived() == Interest.Drop) interest = false
            } else {
                interest = false
                side.ready()
            }
        }
    }

    /** The system refuses the watch at this turn: whoever waits is told, and nothing is armed. */
    @Operation(nonParallelGroup = LOOP)
    fun loopRefused() {
        if (queued.get() > 0) {
            queued.decrementAndGet()
        } else if (!interest) {
            return
        }
        interest = false
        side.refused()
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

class ReadinessWaitArrivalsModel : ReadinessWaitModel() {
    override fun armsEveryWait() = false

    override fun toldOfArrivals() = true
}

class ArmsEveryWait : ReadinessWaitModel() {
    override fun armsEveryWait() = true
}

class ReadyLeavesAbandoned : ReadinessWaitModel() {
    override fun armsEveryWait() = false

    override fun side(wake: (Int, Readiness) -> Unit): Side = Broken(wake, Mutation.ReadyLeavesAbandoned)
}

class ShutReadsThenSets : ReadinessWaitModel() {
    override fun armsEveryWait() = false

    override fun side(wake: (Int, Readiness) -> Unit): Side = Broken(wake, Mutation.ShutReadsThenSets)
}

/** One side of a seat, as the model drives it. */
internal interface Side {
    val now: WaitState<Int>

    fun begin(waiter: Int): Began

    fun abandon(waiter: Int)

    fun ready()

    fun arrived(): Interest

    fun refused()

    fun shut()
}

private class Real(
    private val wait: ReadinessWait<Int>,
) : Side {
    override val now get() = wait.now

    override fun begin(waiter: Int) = wait.begin(waiter)

    override fun abandon(waiter: Int) = wait.abandon(waiter)

    override fun ready() = wait.ready()

    override fun arrived() = wait.arrived()

    override fun refused() = wait.refused()

    override fun shut() = wait.shut()
}

private enum class Mutation { ReadyLeavesAbandoned, ShutReadsThenSets }

/** [ReadinessWait] with one [Mutation]: a control's cell, which MUST fail its check. */
private class Broken(
    private val wake: (Int, Readiness) -> Unit,
    private val mutation: Mutation,
) : Side {
    private val state = AtomicReference<WaitState<Int>>(WaitState.Idle)

    override val now: WaitState<Int> get() = state.get()

    override fun begin(waiter: Int): Began {
        val waiting = WaitState.Waiting(waiter)
        while (true) {
            when (val seen = state.get()) {
                WaitState.Idle -> if (state.compareAndSet(seen, waiting)) return Began.MustArm
                WaitState.Armed -> if (state.compareAndSet(seen, waiting)) return Began.Armed
                WaitState.Shut -> return Began.Shut
                is WaitState.Waiting -> return Began.Busy
            }
        }
    }

    override fun abandon(waiter: Int) {
        val seen = state.get()
        if (seen is WaitState.Waiting && seen.waiter == waiter) state.compareAndSet(seen, WaitState.Armed)
    }

    override fun arrived() = error("no control is told of arrivals")

    override fun refused() = error("no control is refused")

    override fun ready() {
        while (true) {
            when (val seen = state.get()) {
                is WaitState.Waiting ->
                    if (state.compareAndSet(seen, WaitState.Idle)) {
                        wake(seen.waiter, Readiness.Ready)
                        return
                    }
                WaitState.Armed ->
                    when (mutation) {
                        Mutation.ReadyLeavesAbandoned -> return
                        Mutation.ShutReadsThenSets -> if (state.compareAndSet(seen, WaitState.Idle)) return
                    }
                WaitState.Idle, WaitState.Shut -> return
            }
        }
    }

    override fun shut() {
        val seen =
            when (mutation) {
                Mutation.ShutReadsThenSets -> state.get().also { state.set(WaitState.Shut) }
                Mutation.ReadyLeavesAbandoned -> state.getAndSet(WaitState.Shut)
            }
        if (seen is WaitState.Waiting) wake(seen.waiter, Readiness.Closed)
    }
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

private fun refusals(): ModelCheckingOptions =
    options().addCustomScenario {
        parallel {
            thread {
                actor(ReadinessWaitModel::waitForReady)
                actor(ReadinessWaitModel::waitThenGiveUp)
                actor(ReadinessWaitModel::waitForReady)
            }
            thread {
                actor(ReadinessWaitModel::loopTurn)
                actor(ReadinessWaitModel::loopRefused)
                actor(ReadinessWaitModel::loopTurn)
            }
        }
        post { actor(ReadinessWaitModel::finish) }
    }

class ReadinessWaitLincheckTest {
    @Test
    fun aRefusedWatchStrandsNoWaiter() = refusals().check(ReadinessWaitHonestModel::class.java)

    @Test
    fun interestThatStaysAfterAnArrivalQueuesNothingTwiceAndStrandsNoWaiter() = refusals().check(ReadinessWaitArrivalsModel::class.java)

    @Test
    fun waitsGiveUpsReadinessAndCloseQueueNothingTwiceAndStrandNoWaiter() {
        options().check(ReadinessWaitHonestModel::class.java)
    }

    @Test
    fun aReadyThatLeavesAnAbandonedSideAsItWasStrandsTheNextWaiter() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(ReadyLeavesAbandoned::class.java) }
        assertContains(failure.message.orEmpty(), "stranded")
    }

    @Test
    fun aShutThatReadsThenSetsWakesAWaiterTheLoopWokeToo() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(ShutReadsThenSets::class.java) }
        assertContains(failure.message.orEmpty(), "woken twice")
    }

    @Test
    fun armingAgainAfterAnAbandonedWaitQueuesTheTaskTwice() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(ArmsEveryWait::class.java) }
        assertContains(failure.message.orEmpty(), "queued while already queued")
    }
}
