// kotlinx offers no public way to give a dispatcher a time of its own: `delay` looks for Delay on the coroutine's own dispatcher, and without
// it waits in real time. Nothing of it shows in this file's own API.
@file:OptIn(InternalCoroutinesApi::class, ExperimentalCoroutinesApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io.testkit

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.testkit.orders.Awaited
import com.ditchoom.sansio.testkit.orders.Ends
import com.ditchoom.sansio.testkit.orders.EventSource
import com.ditchoom.sansio.testkit.orders.ReadyEvent
import com.ditchoom.sansio.testkit.orders.World
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume

/**
 * A dispatcher whose turns are events of this [World]: whenever several coroutines on it can go on, `everyOrder` runs them in every order, and
 * between any two of them whatever else may come. Its `delay` and timeouts run on the world's clock. Give it to everything the world starts:
 * a coroutine on another dispatcher is not seen, and one on a real one makes the world go differently each time, which is a fault.
 *
 * What a turn reaches is not known, so every order of turns matters: a world with many of them is run as far as its effort goes, the orders with
 * the fewest turns out of their own order first. The turns are named after their coroutine's `CoroutineName`, or its parent's.
 */
@ExperimentalIoApi
@ExperimentalSansIoApi
public fun World.turns(): CoroutineDispatcher = OrderedTurns(this).also { events(it) }

/**
 * Starts [call] on [on] when the event [what] comes, and waits for its answer: an [Awaited] of the world, whose failure may not name a side that
 * ended nothing. A call that is [cancelledBy] an event may be cancelled at any time before its answer; that is an answer too, and this side's end.
 */
@ExperimentalIoApi
@ExperimentalSansIoApi
public fun World.calls(
    what: String,
    on: CoroutineDispatcher,
    whenever: () -> Boolean = { true },
    cancelledBy: CancelledBy = CancelledBy.Nobody,
    call: suspend () -> Outcome<Any, Failure>,
): Awaited {
    val calling = Calling()
    val awaited = awaits(what, began = { calling.job !== Calling.NotStarted })
    may(what, whenever = whenever) {
        calling.job =
            CoroutineScope(on + SupervisorJob() + CoroutineName(what)).launch {
                try {
                    call().fold({ awaited.answered(it) }, { awaited.failed(it) })
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // A coroutine's exception goes to nobody here: the world's next look finds it.
                    calling.threw = Threw.This(e)
                }
            }
        // Also one that was cancelled before its first turn.
        calling.job.invokeOnCompletion { if (it is CancellationException && !awaited.isAnswered) awaited.answered("cancelled") }.let { }
    }
    always("no call throws") { calling.threw.let { if (it is Threw.This) throw it.what else true } }
    if (cancelledBy is CancelledBy.TheEvent) {
        may(cancelledBy.what, whenever = { calling.job.isActive && !awaited.isAnswered }, ends = Ends.OnOurSide) { calling.job.cancel() }
    }
    return awaited
}

/** Whether a call of a world may be cancelled. */
@ExperimentalIoApi
public sealed interface CancelledBy {
    public data object Nobody : CancelledBy

    /** An event named [what] cancels it. */
    @Value
    public class TheEvent(
        public val what: String,
    ) : CancelledBy
}

private class Calling {
    var job: Job = NotStarted
    var threw: Threw = Threw.Nothing

    companion object {
        val NotStarted: Job = Job().apply { cancel() }
    }
}

private sealed interface Threw {
    object Nothing : Threw

    class This(
        val what: Throwable,
    ) : Threw
}

private class OrderedTurns(
    private val world: World,
) : CoroutineDispatcher(),
    Delay,
    EventSource {
    private class Turn(
        val name: String,
        val block: Runnable,
    )

    private val waiting = ArrayList<Turn>()

    /** Coroutines by their job: a name of its own for each, made of its `CoroutineName` or of its parent's and its place among the children. */
    private val names = HashMap<Job, String>()
    private val children = HashMap<String, Int>()
    private val turns = HashMap<String, Int>()

    override fun ready(): List<ReadyEvent> =
        waiting.map { turn ->
            ReadyEvent("turn ${turn.name}") {
                waiting.remove(turn)
                turn.block.run()
            }
        }

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        val name = nameOf(context)
        val turn = (turns[name] ?: 0) + 1
        turns[name] = turn
        waiting += Turn("$turn of $name", block)
    }

    private fun nameOf(context: CoroutineContext): String {
        val job = context[Job] ?: return "a coroutine without a job"
        return names.getOrPut(job) {
            val parent = generateSequence(job.parent) { it.parent }.firstNotNullOfOrNull { names[it] }
            val base = context[CoroutineName]?.name ?: parent?.let { "a child of $it" } ?: "a coroutine"
            val number = (children[base] ?: 0) + 1
            children[base] = number
            if (number == 1) base else "$base #$number"
        }
    }

    override fun scheduleResumeAfterDelay(
        timeMillis: Long,
        continuation: CancellableContinuation<Unit>,
    ) {
        val due = invokeOnTimeout(timeMillis, Runnable { continuation.resume(Unit) }, continuation.context)
        continuation.invokeOnCancellation { due.dispose() }
    }

    override fun invokeOnTimeout(
        timeMillis: Long,
        block: Runnable,
        context: CoroutineContext,
    ): DisposableHandle {
        val at = world.clock.now().raw
        val by = if (timeMillis > (Long.MAX_VALUE - at) / NANOS_PER_MILLI) Long.MAX_VALUE else at + timeMillis * NANOS_PER_MILLI
        val shot = world.clock.wakeAt(Nanos(by), EmptyCoroutineContext, LaneWake { block.run() })
        return DisposableHandle { shot.cancel() }
    }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
