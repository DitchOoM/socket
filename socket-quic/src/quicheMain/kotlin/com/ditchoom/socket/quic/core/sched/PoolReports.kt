@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.sched

import com.ditchoom.socket.loop.reportOnThisThread
import com.ditchoom.socket.quic.core.life.Tier
import com.ditchoom.socket.quic.core.life.Tiers
import com.ditchoom.socket.quic.core.observe.Published
import com.ditchoom.socket.quic.core.time.LoopClock
import com.ditchoom.socket.quic.core.udp.Thrown
import kotlinx.coroutines.Runnable
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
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
) {
    private val boundNanos = stallBound.inWholeNanoseconds
    private val sink = AtomicReference(first)

    /** Any thread: every later observation goes to [to]. */
    fun observe(to: (HandlerObservation) -> Unit) = sink.store(to)

    fun report(observation: HandlerObservation) {
        val to = sink.load()
        contain(Runnable { to(observation) })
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
        worker.stepBegins(clock.now().value, context)
        when (val caught = contain(block)) {
            is Caught.Clean -> Unit
            is Caught.Threw -> stepThrew(worker, context, caught.thrown)
        }
        worker.stepReturned(clock.now().value, boundNanos, this)
    }

    /** [worker]'s running step turns to code of [site]: what it ran until now is timed by itself, under its own site. */
    fun stepTurnsTo(
        worker: PoolWorker,
        site: HandlerSite,
    ) {
        val now = clock.now().value
        worker.stepReturned(now, boundNanos, this)
        worker.stepBegins(now, site)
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
