package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.core.time.LoopClock
import kotlinx.coroutines.Runnable
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.nanoseconds

/**
 * A worker runs two steps that both hold it too long, and two watches look at it from other threads, over the real [PoolWorker]. In every order
 * each step is reported once: by a watch or by its own return, also when a watch that saw the first step goes on after the second was reported.
 *
 * [TheLastOneOnlyModel] is the control: a worker that remembers which step it reported last and not that it is past it. It must fail.
 */
abstract class StallReportModel {
    protected val reports = AtomicInteger()

    protected abstract fun twoSteps()

    protected abstract fun look()

    @Operation(runOnce = true)
    fun theWorkerRunsTwoSteps() = twoSteps()

    @Operation
    fun aWatchLooks() = look()

    @Validate
    fun eachStepIsReportedOnce() = check(reports.get() == 2) { "two steps, ${reports.get()} reports" }
}

class RealStallReportModel : StallReportModel() {
    /** Every reading is later than the one before. */
    private class Ticks : LoopClock {
        private val time = AtomicLong()

        override fun now(): Nanos = Nanos(time.addAndGet(10))
    }

    private val clock = Ticks()
    private val pool =
        HandlerPool(HandlerThreads.Driven(1), "lincheck", ::testContained, stallBound = 1.nanoseconds, clock = clock, offPool = {
        }, watchSteps = { })
    private val worker: PoolWorker = pool.worker(0)

    init {
        pool.observe { if (it is HandlerObservation.Stalled) reports.incrementAndGet() }
        val lane = pool.lane(HandlerOutbox(), LaneName("lane"))
        repeat(2) { lane.dispatch(EmptyCoroutineContext, Runnable { }) }
    }

    override fun twoSteps() = worker.turn().let { }

    override fun look() = worker.watch(clock.now().value, 1, pool.reports)
}

class TheLastOneOnlyModel : StallReportModel() {
    private val running = AtomicInteger()
    private val reported = AtomicInteger()

    override fun twoSteps() {
        for (step in 1..2) {
            running.set(step)
            look()
        }
    }

    override fun look() {
        val step = running.get()
        val seen = reported.get()
        if (step != seen && reported.compareAndSet(seen, step)) reports.incrementAndGet()
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(LincheckBudget.scaled(4_000))
        .addCustomScenario {
            parallel {
                thread { actor(StallReportModel::theWorkerRunsTwoSteps) }
                thread { actor(StallReportModel::aWatchLooks) }
                thread { actor(StallReportModel::aWatchLooks) }
            }
        }

class StallReportLincheckTest {
    @Test
    fun aStepThatHoldsItsThreadIsReportedOnce() = options().check(RealStallReportModel::class.java)
}

class TheLastOneOnlyLincheckTest {
    @Test
    fun aWorkerThatRemembersOnlyTheLastReportIsCaught() {
        val found = assertFailsWith<LincheckAssertionError> { options().check(TheLastOneOnlyModel::class.java) }
        assertContains(found.stackTraceToString(), "two steps, 3 reports")
    }
}
