@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.network.NetworkKind
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos

/** What is held of radio [R]: the hold names its radio in its type, so one radio's never stands in for the other's. */
internal sealed interface Holding<out R : NetworkKind.Radio> {
    data object NotHeld : Holding<Nothing>

    /** Held for as long as the application keeps it. */
    class Held<out R : NetworkKind.Radio>(
        val hold: StandbyHold<R>,
    ) : Holding<R>

    /** Held since [since] only while the connection needs it: the path's answers are late, or this radio carries. */
    class Brief<out R : NetworkKind.Radio>(
        val hold: StandbyHold<R>,
        val since: Nanos,
        val until: Nanos,
        val worth: Worth,
    ) : Holding<R>

    /** Let go: released once the protocol finished its [giveUp]th give-up and no socket is on it, carrying or beside the carrying one. */
    class Leaving<out R : NetworkKind.Radio>(
        val hold: StandbyHold<R>,
        val giveUp: Long,
    ) : Holding<R>
}

/** Whether a brief hold has carried its connection. */
internal enum class Worth { Unused, Carried }

/** One radio of a [StandbyClaims], and what is held of it. */
internal class RadioSlot<R : NetworkKind.Radio>(
    val radio: R,
    private val watcher: HoldWatcher,
) {
    var holding: Holding<R> = Holding.NotHeld
        private set

    /** [hold] is the application's to keep: it is held, and what was held before it is released after it. */
    fun keeps(hold: StandbyHold<R>) {
        val before = holding
        holding = Holding.Held(hold)
        watcher.watch(hold, HoldWait.WhileKept)
        end(before)
    }

    /** [hold] is held from [at] for as long as the connection needs it. */
    fun borrows(
        hold: StandbyHold<R>,
        at: Nanos,
        until: Nanos,
    ) {
        holding = Holding.Brief(hold, at, until, Worth.Unused)
        watcher.watch(hold, HoldWait.AtMost(CLAIM_LIMIT))
    }

    /** What the radio attaches, as far as a move may use it: nothing once it is let go. */
    fun now(): StandbyNow =
        when (val h = holding) {
            is Holding.NotHeld, is Holding.Leaving -> StandbyNow.Unattached
            is Holding.Held -> h.hold.now()
            is Holding.Brief -> h.hold.now()
        }

    /** Whether a move may use what is held. */
    fun usable(): Boolean =
        when (holding) {
            is Holding.Held, is Holding.Brief -> true
            is Holding.NotHeld, is Holding.Leaving -> false
        }

    /** This radio carries the connection: a brief hold was worth it, told once. */
    fun carries(pace: StandbyPace) {
        val h = holding
        if (h !is Holding.Brief || h.worth == Worth.Carried) return
        holding = Holding.Brief(h.hold, h.since, h.until, Worth.Carried)
        pace.carried()
    }

    /** A brief hold that ends at [at] without having carried was needless. */
    fun needlessIfUnused(
        pace: StandbyPace,
        at: Nanos,
    ) {
        val h = holding
        if (h is Holding.Brief && h.worth == Worth.Unused) pace.needless(h.since, at)
    }

    /** What is held is let go with the protocol's [giveUp]th give-up. */
    fun leaves(giveUp: Long) {
        holding =
            when (val h = holding) {
                is Holding.NotHeld -> h
                is Holding.Held -> Holding.Leaving(h.hold, giveUp)
                is Holding.Brief -> Holding.Leaving(h.hold, giveUp)
                is Holding.Leaving -> Holding.Leaving(h.hold, giveUp)
            }
    }

    /**
     * A hold let go is released once the protocol [gaveUp] what was on its way there and [use] says no socket on this radio is left: neither the carrying one
     * nor a second, such as a move that succeeded and does not carry yet.
     */
    fun settle(
        gaveUp: Long,
        use: RadioUse,
    ) {
        when (val h = holding) {
            is Holding.NotHeld, is Holding.Held, is Holding.Brief -> Unit
            is Holding.Leaving -> if (gaveUp >= h.giveUp && use == RadioUse.None) release()
        }
    }

    /** Releases what is held, if anything is: once. */
    fun release() {
        val before = holding
        holding = Holding.NotHeld
        end(before)
    }

    private fun end(held: Holding<R>) {
        val hold =
            when (held) {
                is Holding.NotHeld -> return
                is Holding.Held -> held.hold
                is Holding.Brief -> held.hold
                is Holding.Leaving -> held.hold
            }
        watcher.leave(hold)
        hold.release()
    }
}
