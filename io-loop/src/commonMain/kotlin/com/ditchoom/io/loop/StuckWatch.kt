@file:OptIn(EngineApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io.loop

import com.ditchoom.io.GaugeTicket
import com.ditchoom.io.HeldShot
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LateLoopSink
import com.ditchoom.io.LateLoops
import com.ditchoom.io.LookClock
import com.ditchoom.io.LoopDebts
import com.ditchoom.io.LoopStands
import com.ditchoom.io.LoopTells
import com.ditchoom.io.StuckLoop
import com.ditchoom.io.ownWork
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LaneWake
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.incrementAndFetch
import com.ditchoom.sansio.Nanos as ClockNanos

/** What a loop shows of itself to a thread that is not its own. */
@InternalIoApi
sealed interface LoopStanding {
    /** It owes nothing. It sleeps until somebody hands it something, or until [due] on its own clock, [sleepsFor] nanoseconds from now. */
    class Idle(
        val due: NextDue,
        val sleepsFor: Long,
    ) : LoopStanding

    /** It [owes] something, and its newest step is number [step]. */
    class Owes(
        val stands: LoopStands,
        val owes: LoopDebts,
        val step: Long,
    ) : LoopStanding

    /** It makes steps while it is looked at. */
    data object Moving : LoopStanding
}

/** The loop a [StuckWatch] looks at. Both calls are for any thread. */
internal interface WatchedLoop {
    fun standing(): LoopStanding

    /** The loop's name and its steps, for a report of [stuck] over [still] nanoseconds. */
    fun report(
        stuck: LoopStanding.Owes,
        still: Long,
        bound: Long,
    ): StuckLoop
}

/**
 * Tells the observers of a loop's connections that the loop is stuck: two looks, [boundNanos] apart, both find that it owes something and has
 * not made one step in between. Time alone never decides: a loop that sleeps and owes nothing is idle for as long as it likes, and one that
 * makes steps is late at the worst.
 *
 * No thread and no timer that repeats: a look is one wake of [clock]. It is asked for as the loop leaves idle ([leftIdle]: its turn begins,
 * or a thread wakes it), by whoever makes it leave, and only while somebody listens. A look that finds the loop idle asks for no other, or,
 * where the loop sleeps towards a time, for one after that time.
 *
 * The look judges itself as well: one that came late (the machine stood still, the process was stopped) says nothing of the loop, which
 * stood still with it. It counts as a first look.
 */
@InternalIoApi
class StuckWatch internal constructor(
    private val loop: WatchedLoop,
    looks: LookClock = LookClock.Process,
    private val boundNanos: Long = LateLoops.BOUND_NANOS,
) : LoopTells {
    private val clock = looks.clock

    // ── who listens: links that are never changed, a listener that left is skipped and swept out with the others that did ──

    private sealed interface Listeners {
        data object None : Listeners
    }

    private class Listening(
        val sink: LateLoopSink,
    ) {
        val left = AtomicInt(0)

        /** The step of the stall this one was told of last. */
        val toldOf = AtomicLong(NEVER)
    }

    private class Listener(
        val who: Listening,
        val next: Listeners,
    ) : Listeners

    private val listeners = AtomicReference<Listeners>(Listeners.None)
    private val added = AtomicInt(0)
    private val gone = AtomicInt(0)

    override fun tell(sink: LateLoopSink): GaugeTicket {
        val who = Listening(sink)
        while (true) {
            val seen = listeners.load()
            if (listeners.compareAndSet(seen, Listener(who, seen))) break
        }
        added.incrementAndFetch().let { }
        // The loop may be in the middle of something already.
        leftIdle()
        return GaugeTicket {
            if (who.left.compareAndSet(0, 1) && gone.incrementAndFetch() * 2 > added.load()) sweep()
        }
    }

    /** Takes the listeners that left out of the chain: run once as many left as stay, so that each costs its share and no more. */
    private fun sweep() {
        while (true) {
            val seen = listeners.load()
            var kept: Listeners = Listeners.None
            var count = 0
            var at = seen
            while (at is Listener) {
                if (at.who.left.load() == 0) {
                    kept = Listener(at.who, kept)
                    count++
                }
                at = at.next
            }
            if (!listeners.compareAndSet(seen, kept)) continue
            added.store(count)
            gone.store(0)
            return
        }
    }

    // ── the look that is asked for ──

    private sealed interface Look {
        data object NotAsked : Look
    }

    /** How far off a look is. */
    private enum class Reach {
        /** Within the bound: a loop that leaves idle needs no other. */
        Near,

        /** After the time that a loop which sleeps wakes at. */
        Far,
    }

    /** One wake of the clock, at [at]. */
    private class Asked(
        val at: Long,
        val reach: Reach,
    ) : HeldShot(),
        Look

    private val look = AtomicReference<Look>(Look.NotAsked)

    /** What the last look found, and when. */
    private sealed interface Seen {
        data object Nothing : Seen

        class Owing(
            val step: Long,
            val at: Long,
        ) : Seen
    }

    private val seen = AtomicReference<Seen>(Seen.Nothing)

    /** The step of the stall [LateLoops] was told of last. */
    private val processToldOf = AtomicLong(NEVER)

    /** The loop's turn begins, or a thread wakes it. One load where nobody listens, two where a look is asked for already. */
    fun leftIdle() {
        if (listeners.load() === Listeners.None) return
        ask(boundNanos, Reach.Near)
    }

    private fun ask(
        within: Long,
        reach: Reach,
    ) {
        while (true) {
            val before = look.load()
            if (before is Asked && (before.reach == Reach.Near || reach == Reach.Far)) return
            val asked = Asked(clock.now().raw + within, reach)
            if (!look.compareAndSet(before, asked)) continue
            if (before is Asked) before.drop()
            asked.held(clock.wakeAt(ClockNanos(asked.at), ownWork, LaneWake { lookNow(asked) }))
            return
        }
    }

    private fun lookNow(asked: Asked) {
        // Taken before the loop is looked at: a loop that leaves idle after this look asks for the next one itself.
        if (!look.compareAndSet(asked, Look.NotAsked)) return
        if (listeners.load() === Listeners.None) return
        val now = clock.now().raw
        when (val standing = loop.standing()) {
            is LoopStanding.Owes -> owing(standing, now, lateBy = now - asked.at)
            LoopStanding.Moving -> ask(boundNanos, Reach.Near)
            is LoopStanding.Idle -> {
                seen.store(Seen.Nothing)
                if (standing.due != NextDue.None) ask(maxOf(standing.sleepsFor, 0L) + boundNanos, Reach.Far)
            }
        }
    }

    private fun owing(
        standing: LoopStanding.Owes,
        now: Long,
        lateBy: Long,
    ) {
        val before = seen.load()
        if (before !is Seen.Owing || before.step != standing.step || lateBy > boundNanos / 2) {
            seen.store(Seen.Owing(standing.step, now))
            return ask(boundNanos, Reach.Near)
        }
        // No other look is asked for: the turn the loop comes back with does that, and so does somebody new who listens.
        tell(standing.step, loop.report(standing, now - before.at, boundNanos))
    }

    private fun tell(
        step: Long,
        report: StuckLoop,
    ) {
        if (processToldOf.exchange(step) != step) LateLoops.report(report)
        var at = listeners.load()
        while (at is Listener) {
            if (at.who.left.load() == 0 && at.who.toldOf.exchange(step) != step) told(at.who.sink, report)
            at = at.next
        }
    }

    /** One that throws is reported on this thread, and the next is still told. */
    private fun told(
        sink: LateLoopSink,
        report: StuckLoop,
    ) = try {
        sink.stuck(report)
    } catch (failure: Throwable) {
        reportOnThisThread(failure)
    }

    /** For a test: whether a look is asked for, and whether that is the far one of a loop that sleeps towards a time. */
    internal fun asked(): String =
        when (val now = look.load()) {
            is Asked -> now.reach.name
            Look.NotAsked -> "none"
        }

    /** For a test: whether somebody hears of the loop. */
    internal fun isListenedTo(): Boolean = listeners.load() !== Listeners.None

    private companion object {
        const val NEVER = Long.MIN_VALUE
    }
}
