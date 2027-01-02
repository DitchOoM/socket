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
 *
 * The first end keeps its report here, and every later end (the app's close after the owner's, or the reverse) tells that same report again:
 * a later end claims nothing the first did not. The owner counts the connection once, through [held]'s `leave` when the connection ended
 * before the owner took it, else through the end the owner asks for.
 */
internal class OwnerPlace {
    private sealed interface Standing {
        /** With no owner (yet). */
        object Unplaced : Standing

        class Held(
            val leave: (ShutdownReport) -> Boolean,
        ) : Standing

        /** An end won the right to be the first and is making its report: a moment, with nothing that suspends. */
        object Ending : Standing

        /** Over: the first end left [report]. */
        sealed class Over(
            val report: ShutdownReport,
        ) : Standing

        /** The owner has heard the report. */
        class Heard(
            report: ShutdownReport,
        ) : Over(report)

        /** Nobody told the owner: its own end, which asks, is the one to hear it. */
        class Unheard(
            report: ShutdownReport,
        ) : Over(report)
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
            when (val now = standing.load()) {
                Standing.Ending -> continue
                is Standing.Unheard -> return leaveWith(leave, now)
                is Standing.Heard -> return
                else -> if (standing.compareAndSet(now, Standing.Held(leave))) return
            }
        }
    }

    /**
     * An end somebody asked for: the first one's [report] says what it left, to who asked and to the owner; a later one tells that report again.
     * When the owner's own end took the connection before its leave could be heard, the owner has the report from the end it asked for, and
     * that is the one place it counts.
     */
    fun over(report: () -> ShutdownReport): ShutdownReport {
        while (true) {
            when (val now = standing.load()) {
                is Standing.Over -> return now.report
                Standing.Ending -> continue
                else ->
                    if (standing.compareAndSet(now, Standing.Ending)) {
                        val made = report()
                        // Nobody held it (yet): the place that comes after this end is given back with this report (held), so it counts once.
                        standing.store(if (now is Standing.Held && now.leave(made)) heard(made) else Standing.Unheard(made))
                        return made
                    }
            }
        }
    }

    /**
     * The end that came with nobody waiting for it: the owner hears what [report] says was left. An owner that is ending does not hear, but asks:
     * it is kept until then. [report] runs before this end is the first one, so that nobody who asks finds it over and its report still missing; it
     * may run beside the one of an end that is asked for, and then counts for nothing.
     */
    fun overAlone(report: () -> ShutdownReport) {
        val made = report()
        while (true) {
            val now = standing.load()
            if (now is Standing.Over || now === Standing.Ending) return
            val over = Standing.Unheard(made)
            if (!standing.compareAndSet(now, over)) continue
            if (now is Standing.Held) leaveWith(now.leave, over)
            return
        }
    }

    private fun leaveWith(
        leave: (ShutdownReport) -> Boolean,
        over: Standing.Unheard,
    ) {
        if (leave(over.report)) standing.compareAndSet(over, heard(over.report)).let { }
    }

    private fun heard(report: ShutdownReport): Standing.Over =
        if (report ===
            ShutdownReport.Clean.Confirmed
        ) {
            heardConfirmed
        } else {
            Standing.Heard(report)
        }

    private companion object {
        /** The usual end, shared: a connection whose end was clean costs no word for the report it keeps. */
        val heardConfirmed = Standing.Heard(ShutdownReport.Clean.Confirmed)
    }
}

/** What cut the requests a connection still had when its link came to [end]: our own end of it is the limit it was given, all else took the peer away. */
internal fun whyCut(end: Failure): UnfinishedWhy {
    val how = end.asEnd()
    return if (how is End.ByUs) UnfinishedWhy.LimitReached else UnfinishedWhy.PeerGone(how)
}
