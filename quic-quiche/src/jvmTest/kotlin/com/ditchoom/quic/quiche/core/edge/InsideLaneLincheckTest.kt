package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.Pushed
import com.ditchoom.io.loop.Shut
import com.ditchoom.io.loop.WorkInbox
import com.ditchoom.quic.quiche.LincheckBudget
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.sched.NextPass
import kotlinx.coroutines.Runnable
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test

/**
 * An [InsideLane] whose steps other threads queue while its connection takes turns, several to a pass of the loop, and ends; a step
 * is short or takes a whole pass's budget, so a pass is spent or not. The audit: every step runs once, never two at a time, the
 * steps one thread queued in its order, a step inside the connection on the thread that is, and no pass more than its budget and
 * the step that passed it.
 */
class InsideLaneLincheckTest {
    private val inbox = WorkInbox<ConnWork, ConnEnd>()

    /** What waits for the loop's next pass. The connection may have ended, or the loop stopped, by then. */
    private val port = ConcurrentLinkedQueue<ConnWork>()

    /** What the endpoint's own lane runs after the connection's end, on whichever thread that is. */
    private val endpoint = ConcurrentLinkedQueue<Runnable>()
    private val clock = AtomicLong()
    private val passes = AtomicLong()
    private val queued = AtomicInteger()
    private val ran = AtomicInteger()
    private val running = AtomicInteger()
    private val broken = ConcurrentLinkedQueue<String>()

    /** By thread: how many steps it queued, and how many of those ran. */
    private val queuedBy = Array(MOST_THREADS) { AtomicInteger() }
    private val ranOf = Array(MOST_THREADS) { AtomicInteger() }

    /** The connection's own thread, while it takes a turn. */
    @Volatile private var inside = NOBODY

    @Volatile private var place = StepPlace.Inside

    /** The pass whose steps are timed, and what they took. */
    private var timed = -1L
    private var spent = 0L

    private val lane =
        InsideLane(
            object : LaneHost {
                override fun handToLoop(work: LaneWork) = push(work)

                // The loop's port, whose next pass brings the work to the connection.
                override fun inNextPass(work: LaneWork) = NextPass { port.add(work) }

                override fun pass(): Long = passes.get()

                override fun place(): StepPlace = place

                override fun afterEnd(steps: Runnable) {
                    endpoint.add(steps)
                }

                override fun stepsTook(nanos: Long) = Unit

                override fun nowNanos(): Long = clock.get()

                override val turnNanos: Long get() = BUDGET
            },
        )

    private fun push(work: ConnWork) {
        when (val pushed = inbox.push(work)) {
            is Shut<ConnEnd> -> work.gone(pushed.end)
            is Pushed.Open -> Unit
        }
    }

    /** What the port had when the pass began goes to the connection, as [com.ditchoom.quic.quiche.core.conn.NextPassWork] does. */
    private fun beginsPass() {
        passes.incrementAndGet()
        repeat(port.size) { port.poll()?.let(::push) }
    }

    private inner class Step(
        private val by: Int,
        private val number: Int,
        private val takes: Long,
    ) : Runnable {
        override fun run() {
            if (running.incrementAndGet() != 1) broken.add("a step ran beside another")
            if (ranOf[by].getAndIncrement() != number) broken.add("step $number of thread $by ran out of its order")
            if (lane.place() == StepPlace.Inside) {
                if (inside != Thread.currentThread().id) broken.add("a step ran off its connection")
                if (timed != passes.get()) spent = 0L
                timed = passes.get()
                if (spent >= BUDGET) broken.add("a step ran in a pass already spent")
                spent += takes
            }
            clock.addAndGet(takes)
            ran.incrementAndGet()
            running.decrementAndGet()
        }
    }

    /** The calling thread, by a small number of its own. */
    private val names = ConcurrentLinkedQueue<Long>()

    private fun queue(takes: Long) {
        val me = Thread.currentThread().id
        if (me !in names) names.add(me)
        val by = names.indexOf(me)
        queued.incrementAndGet()
        lane.dispatch(EmptyCoroutineContext, Step(by, queuedBy[by].getAndIncrement(), takes))
    }

    /** Another thread resumes a coroutine of the lane. */
    @Operation
    fun resumed() = queue(SHORT)

    @Operation
    fun resumedForLong() = queue(BUDGET)

    /** The loop's pass, and the connection's turn in it: the work it was handed, then a walk that resumes a step. */
    @Operation(nonParallelGroup = "connection")
    fun pass() {
        beginsPass()
        turn(SHORT)
    }

    /** One more turn in the same pass, as whoever is inside makes for every work it finds. */
    @Operation(nonParallelGroup = "connection")
    fun turnAgain() = turn(BUDGET)

    private fun turn(takes: Long) {
        if (place == StepPlace.AfterEnd) return
        inside = Thread.currentThread().id
        inbox.drain { (it as LaneWork).inTurn() }
        lane.gather()
        queue(takes)
        lane.run()
        inside = NOBODY
    }

    /** The connection ends in a turn: its end is published, then its inbox is shut, as [com.ditchoom.quic.quiche.core.conn.ended] does. */
    @Operation(nonParallelGroup = "connection")
    fun end() {
        if (place == StepPlace.AfterEnd) return
        place = StepPlace.AfterEnd
        lane.gather()
        inbox.shut(ConnEnd.Released) { it.gone(ConnEnd.Released) }
        queue(SHORT)
        lane.run()
    }

    /** The endpoint's lane, a thread of its own, runs what the ended connection left. */
    @Operation
    fun endpointRuns() {
        endpoint.poll()?.run()
    }

    /** The connection takes the turns it was asked for, and no other: a step nobody asked a turn for is a step lost. */
    @Validate
    fun validate() {
        inside = Thread.currentThread().id
        var turns = 0
        while (port.isNotEmpty() || !inbox.looksEmpty() || endpoint.isNotEmpty()) {
            check(++turns <= MOST_TURNS) { "the lane asks for turns and does nothing in them" }
            beginsPass()
            inbox.drain { (it as LaneWork).inTurn() }
            while (true) endpoint.poll()?.run() ?: break
        }
        check(broken.isEmpty()) { broken.joinToString() }
        check(ran.get() == queued.get()) { "${queued.get()} steps queued, ${ran.get()} run" }
    }

    @Test
    fun everyStepRunsOnceAloneAndInItsOrderWhoeverQueuesItAndWheneverTheConnectionEnds() {
        ModelCheckingOptions()
            .threads(3)
            .actorsPerThread(3)
            .actorsBefore(0)
            .actorsAfter(0)
            .iterations(LincheckBudget.scaled(30))
            .invocationsPerIteration(LincheckBudget.scaled(2_000))
            .sequentialSpecification(InsideLaneSpec::class.java)
            .check(this::class)
    }

    private companion object {
        const val NOBODY = -1L

        /** What a pass's steps may take, and a long step takes. */
        const val BUDGET = 10L
        const val SHORT = 0L
        const val MOST_THREADS = 6

        /** Far more than the few steps a scenario queues, each of which takes a turn. */
        const val MOST_TURNS = 50
    }
}

/** The operations answer nothing; the audit is [InsideLaneLincheckTest.validate]. */
@Suppress("unused")
class InsideLaneSpec {
    fun resumed() = Unit

    fun resumedForLong() = Unit

    fun pass() = Unit

    fun turnAgain() = Unit

    fun end() = Unit

    fun endpointRuns() = Unit
}
