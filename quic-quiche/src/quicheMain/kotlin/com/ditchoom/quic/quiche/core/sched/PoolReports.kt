@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.io.loop.Published
import com.ditchoom.io.loop.reportOnThisThread
import com.ditchoom.quic.quiche.core.life.Tier
import com.ditchoom.quic.quiche.core.life.Tiers
import com.ditchoom.quic.quiche.core.observe.LoopCounts
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.udp.Thrown
import kotlinx.coroutines.Runnable
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

/**
 * A pool's observation stream and the steps it times: a step is contained, timed against [stallBound], and reported
 * stalled once, by its own return or by a loop's watch while it still runs. A sink that throws loses that observation.
 */
@Published
internal class PoolReports(
    stallBound: Duration,
    private val clock: LoopClock,
    private val contain: (Runnable) -> Caught,
    /** Where observations go until [observe] says otherwise. */
    first: (HandlerObservation) -> Unit,
    /** Whose time each step's is added to: its loop's, for a pool its loop runs. */
    private val tally: StepTally = StepTally.None,
) {
    private val boundNanos = stallBound.inWholeNanoseconds
    private val sink = AtomicReference(first)

    /** Any thread: every later observation goes to [to]. */
    fun observe(to: (HandlerObservation) -> Unit) = sink.store(to)

    fun report(observation: HandlerObservation) {
        val to = sink.load()
        val _ = contain(Runnable { to(observation) }) // a sink that throws loses this observation, as the class says
    }

    /**
     * [worker] runs one step. What it throws is contained: an exception is reported, and an `Error` is reported and also
     * told to the thread's uncaught handler, as the process tier is.
     */
    fun runStep(
        worker: PoolWorker,
        block: Runnable,
        context: CoroutineContext,
    ) {
        val began = clock.now().value
        worker.stepBegins(began, context)
        when (val caught = contain(block)) {
            is Caught.Clean -> Unit
            is Caught.Threw -> stepThrew(worker, context, caught.thrown)
        }
        val ended = clock.now().value
        // The two readings that time the step for its stall report time it for its loop and its stream's place too.
        tally.stepRan(ended - began)
        // A placed stream's step: its seat counts it out, and its steer weighs it.
        val seat = context[ContinuationInterceptor]
        if (seat is StreamSeat) seat.stepped(ended - began, boundNanos, ended)
        worker.stepReturned(ended, boundNanos, this)
    }

    /**
     * [worker]'s running step turns to code of [site]: what it ran until now is timed by itself, under its own site.
     * Answers how long that part took.
     */
    fun stepTurnsTo(
        worker: PoolWorker,
        site: HandlerSite,
    ): Long {
        val now = clock.now().value
        val took = now - worker.stepBegan()
        worker.stepReturned(now, boundNanos, this)
        worker.stepBegins(now, site)
        return took
    }

    /** The stall watch over [workers]: each running step held over the bound is reported once. */
    fun watch(workers: Array<PoolWorker>) {
        val now = clock.now().value
        for (i in workers.indices) workers[i].watch(now, boundNanos, this)
    }

    private fun stepThrew(
        worker: PoolWorker,
        context: CoroutineContext,
        thrown: Thrown,
    ) {
        when (val lane = worker.holding()) {
            is HandlerLane ->
                HandlerObservation.StepThrew(lane.connection, siteOf(context), thrown).let {
                    report(it)
                    lane.steps.reported(it)
                }
            is ReadyTake.None -> Unit
        }
        when (Tiers.of(thrown.throwable)) {
            Tier.Connection -> Unit
            Tier.Process -> reportOnThisThread(thrown.throwable)
        }
    }
}

/** Whose time a pool's steps add to. */
internal sealed interface StepTally {
    /** Nobody's: a pool of worker threads. */
    data object None : StepTally

    /** The loop's whose thread runs the pool: what it spends in handler steps, which its load window counts. */
    class Loop(
        val counts: LoopCounts,
        /** Whether the loop still runs the pool's steps: after it stopped they run elsewhere, and are not its time. */
        val onLoop: () -> Boolean,
    ) : StepTally
}

/** A step of [nanos] ran on the pool: its loop's time, if it is anyone's. */
internal fun StepTally.stepRan(nanos: Long) =
    when (this) {
        is StepTally.None -> Unit
        is StepTally.Loop -> if (onLoop()) counts.stepRan(nanos) else Unit
    }
