@file:OptIn(
    com.ditchoom.sansio.EngineApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    ExperimentalAtomicApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.http.client

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.asEnd
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Placed
import com.ditchoom.transport.ShutdownReport
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The place a connection has with its owner, and whether the connection is over: one word, so that the end that counts is the end the owner
 * hears of. Any thread.
 */
internal class OwnerPlace {
    private sealed interface Standing {
        /** With no owner (yet). */
        object Unplaced : Standing

        class Held(
            val leave: (ShutdownReport) -> Boolean,
        ) : Standing

        /** Over: an end was the first. [unheard] is what it left and nobody was told, for the one who asks next. */
        class Over(
            val unheard: ShutdownReport,
        ) : Standing
    }

    private val standing = AtomicReference<Standing>(Standing.Unplaced)

    /** Whether an owner has a place for it now. */
    fun isHeld(): Boolean = standing.load() is Standing.Held

    /** [owner] admitted it at [place]. */
    fun heldBy(
        owner: ConnectionScope,
        place: Placed,
    ) = held { owner.leave(place, it) }

    /**
     * It has a place, which [leave] gives back with what it left; one that is over already leaves at once. [leave] answers whether the owner heard:
     * one whose own end runs does not, because it asks.
     */
    fun held(leave: (ShutdownReport) -> Boolean) {
        while (true) {
            val now = standing.load()
            if (now is Standing.Over) return leaveWith(leave, now)
            if (standing.compareAndSet(now, Standing.Held(leave))) return
        }
    }

    /** The first end somebody asked for: [report] says what it left, to who asked and to the owner. A later one answers what nobody heard yet, once. */
    fun over(report: () -> ShutdownReport): ShutdownReport =
        when (val was = standing.exchange(told)) {
            is Standing.Over -> was.unheard
            Standing.Unplaced -> report()
            is Standing.Held -> report().also { was.leave(it).let { } }
        }

    /**
     * The end that came with nobody waiting for it: the owner hears what [report] says was left. An owner that is ending does not hear, but asks:
     * it is kept until then. [report] runs before this end is the first one, so that nobody who asks finds it over and its report still missing; it
     * may run beside the one of an end that is asked for, and then counts for nothing.
     */
    fun overAlone(report: () -> ShutdownReport) {
        val over = Standing.Over(report())
        while (true) {
            val now = standing.load()
            if (now is Standing.Over) return
            if (!standing.compareAndSet(now, over)) continue
            if (now is Standing.Held) leaveWith(now.leave, over)
            return
        }
    }

    private fun leaveWith(
        leave: (ShutdownReport) -> Boolean,
        over: Standing.Over,
    ) {
        if (leave(over.unheard)) standing.compareAndSet(over, told).let { }
    }

    private companion object {
        val told = Standing.Over(ShutdownReport.Clean.Confirmed)
    }
}

/** What cut the requests a connection still had when its link came to [end]: our own end of it is the limit it was given, all else took the peer away. */
internal fun whyCut(end: Failure): UnfinishedWhy {
    val how = end.asEnd()
    return if (how is End.ByUs) UnfinishedWhy.LimitReached else UnfinishedWhy.PeerGone(how)
}
