@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.io

import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Shown
import kotlin.time.Duration

/** What part of its turn a loop is in, as its last step says. */
sealed interface TurnPart {
    /** The turn began: its deadlines run, or what the loop does before it looks at anything else. */
    data object Beginning : TurnPart

    /** An item that was handed to the loop runs. */
    data object Work : TurnPart

    /** The code of the socket the loop knows as [seat] runs. */
    @Value
    class Serving(
        val seat: Int,
    ) : TurnPart

    /** Steps of application code that only the loop's thread runs. */
    data object Handlers : TurnPart

    /** Between two of these. */
    data object Between : TurnPart
}

/** Where the thread of a loop is. */
sealed interface LoopStands {
    /** In the system's wait: the kernel has not returned, or the thread was not run since it did. */
    data object InKernel : LoopStands

    /** In its turn [turn], held by what [part] names. */
    @Value
    class InTurn(
        val turn: Long,
        val part: TurnPart,
    ) : LoopStands
}

/** One thing a loop owes: an idle loop owes none, however long it sleeps. */
sealed interface LoopDebt {
    /** Something was handed to it, or a thread woke it, and it has not come to take it. */
    data object Work : LoopDebt

    /** It asked to be woken at a time that is [past] by. */
    @Value
    class Deadline(
        val past: Duration,
    ) : LoopDebt

    /** The system named sockets that are ready, and [waiting] of them wait behind the one that is served. */
    @Value
    class Seats(
        val waiting: Int,
    ) : LoopDebt

    /** The turn that began has not ended: no socket is looked at until it does. */
    data object Turn : LoopDebt
}

/** What a loop owes, one thing at least. */
@Value
class LoopDebts(
    val first: LoopDebt,
    val others: List<LoopDebt>,
) {
    val all: List<LoopDebt> get() = listOf(first) + others

    override fun toString(): String = all.toString()
}

/**
 * Loop [loop], on the thread numbered [thread], is stuck: two looks at it, [still] apart (over [bound]), both found that it [owes] something
 * and that it made not one step in between. [steps] are its last ones, the newest last. Made once for each stall, by whoever looked and never
 * by the loop: `LoopLate` is what a loop says of itself once it is back.
 */
@Value
class StuckLoop
    @InternalIoApi
    constructor(
        val loop: String,
        val thread: Long,
        val stands: LoopStands,
        val owes: LoopDebts,
        val still: Duration,
        val bound: Duration,
        val steps: List<LoopStepSeen>,
    )

/**
 * The loop that serves this connection, or link, or QUIC connection, is stuck, as [report] says: it owes something and has not made one
 * step for a bound (1 s, fixed; a loop that owes nothing is idle for as long as it likes and is never told). Level
 * [com.ditchoom.sansio.Level.Problem]. Told from outside the loop, once for each stall, to every observed connection on it, in the layer of
 * that connection: TCP's `Tcp`, a datagram link's `DatagramLayer`, QUIC's `Quic`. Told only when it happens; a healthy loop pays nothing.
 *
 * ```kotlin skip="the log and the metric are the app's own"
 * config.observe(Tcp.Problem + Quic.Problem) { e ->
 *     when (e) {
 *         is LoopStuck -> {
 *             val r = e.report
 *             metrics.stuck(r.loop, r.still)
 *             when (val at = r.stands) {
 *                 LoopStands.InKernel -> log.error("${r.loop} is in the system's wait and owes ${r.owes}")
 *                 is LoopStands.InTurn -> log.error("${r.loop} is held in turn ${at.turn}, at ${at.part}")
 *             }
 *         }
 *         else -> {}
 *     }
 * }
 * ```
 */
@SubclassOptInRequired(InternalIoApi::class)
interface LoopStuck : Observed {
    /** What the loop stands in, what it owes and the steps it made last. */
    val report: StuckLoop
}

/** The parts of [report], as every layer's fact writes them. Names of ours and numbers only. */
@InternalIoApi
fun FactWriter.put(report: StuckLoop) {
    put("loop", Shown(report.loop))
    put("thread", report.thread)
    put("stands", Shown(report.stands.toString()))
    put("owes", Shown(report.owes.toString()))
    put("still", report.still)
    put("bound", report.bound)
    put("steps", Shown(report.steps.joinToString(separator = "\n", prefix = "\n") { "    " + it.line() }))
}

/** Where a connection's observer hears of the loop that serves it. */
@InternalIoApi
fun interface LoopTells {
    /** Any thread: [sink] is told when the loop is stuck, until the ticket's [GaugeTicket.stopped]. */
    fun tell(sink: LateLoopSink): GaugeTicket

    companion object {
        /** No loop of ours serves it (Network.framework, Node). */
        val NoLoop: LoopTells = LoopTells { GaugeTicket { } }
    }
}
