@file:OptIn(ExperimentalSansIoApi::class, ExperimentalAtomicApi::class, InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.OneShot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.selects.select
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext

/**
 * The one timer of every receiver that is resting after failed reads ([FailedReads]) on a clock, however many rest at once. They wait on
 * a list ordered by their due times, and the clock holds one wake: for the earliest. When it comes, every receiver that is due is let go
 * and the wake is asked again for the next one; a receiver that is due earlier than the wake replaces it; the last one to leave drops it.
 *
 * No lock: the list and the wake it names are one immutable [State], changed by compare-and-set; the clock is asked after a change won,
 * and a wake that was replaced meanwhile finds that it is no longer the armed one and does nothing.
 *
 * The wake runs on [on], the timer's own: never on the dispatcher of a receiver, which may be closed while others still rest.
 */
internal class PauseTimer(
    private val clock: Clock,
    private val on: CoroutineContext = Dispatchers.Default,
) {
    private class Waiter(
        val due: Long,
    ) {
        val over = CompletableDeferred<Unit>()
    }

    /** The wake that the clock holds for [at], dropped once it is replaced; the clock's answer may come after the replacement. */
    private class Armed(
        val at: Long,
    ) {
        private val shot = AtomicReference<OneShot>(OneShot.None)
        private val dropped = AtomicBoolean(false)

        fun held(by: OneShot) {
            shot.store(by)
            if (dropped.load()) by.cancel()
        }

        fun drop() {
            dropped.store(true)
            shot.load().cancel()
        }
    }

    private class State(
        val waiting: List<Waiter>,
        val armed: Armed,
    )

    private val none = Armed(Long.MAX_VALUE)
    private val state = AtomicReference(State(emptyList(), none))

    /** Suspends until [due] on the clock, or until [closed] ends. */
    suspend fun restUntil(
        due: Nanos,
        closed: Job,
    ) {
        if (due.raw <= clock.now().raw) return
        val me = Waiter(due.raw)
        while (true) {
            val seen = state.load()
            val earlier = me.due < seen.armed.at
            val armed = if (earlier) Armed(me.due) else seen.armed
            if (!state.compareAndSet(seen, State((seen.waiting + me).sortedBy { it.due }, armed))) continue
            if (earlier) {
                arm(armed)
                if (seen.armed !== none) seen.armed.drop()
            }
            break
        }
        try {
            select {
                me.over.onAwait { }
                closed.onJoin { }
            }
        } finally {
            leave(me)
        }
    }

    private fun arm(armed: Armed) {
        armed.held(clock.wakeAt(Nanos(armed.at), on, LaneWake { fired(armed) }))
    }

    /** The wake of [was] came: lets go everyone who is due, and asks for the wake of the next. */
    private fun fired(was: Armed) {
        val now = clock.now().raw
        while (true) {
            val seen = state.load()
            if (seen.armed !== was) return
            val due = seen.waiting.filter { it.due <= now }
            val rest = seen.waiting.filter { it.due > now }
            val next = if (rest.isEmpty()) none else Armed(rest[0].due)
            if (!state.compareAndSet(seen, State(rest, next))) continue
            due.forEach { it.over.complete(Unit) }
            if (next !== none) arm(next)
            return
        }
    }

    private fun leave(me: Waiter) {
        while (true) {
            val seen = state.load()
            if (me !in seen.waiting) return
            val rest = seen.waiting - me
            // The last one out drops the wake. Otherwise it stays: it may be early for those who are left, and then it asks again.
            val armed = if (rest.isEmpty()) none else seen.armed
            if (!state.compareAndSet(seen, State(rest, armed))) continue
            if (rest.isEmpty() && seen.armed !== none) seen.armed.drop()
            return
        }
    }

    /** The timer the process's receivers share, and the clocks it was made for. */
    private sealed interface Shared {
        data object Unset : Shared

        class Held(
            val clocks: Clocks,
            val timer: PauseTimer,
        ) : Shared
    }

    internal companion object {
        private val shared = AtomicReference<Shared>(Shared.Unset)

        /**
         * The timer of [clocks]: every receiver on the same clocks shares one (the process's receivers all hold the process's clocks, which
         * is the case that counts), and clocks that are not the ones held now (a simulation's own) get a timer of their own that takes the
         * place.
         */
        fun of(clocks: Clocks): PauseTimer {
            while (true) {
                val seen = shared.load()
                if (seen is Shared.Held && seen.clocks === clocks) return seen.timer
                val made = PauseTimer(clocks.monotonic)
                if (shared.compareAndSet(seen, Shared.Held(clocks, made))) return made
            }
        }
    }
}
