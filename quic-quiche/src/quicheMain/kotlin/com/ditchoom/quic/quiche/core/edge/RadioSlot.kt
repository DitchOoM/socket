package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.CallerSide
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.SingleOwner
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.quiche.core.conn.Carried
import com.ditchoom.quic.quiche.core.udp.SocketPin
import kotlinx.coroutines.Job

/** What a client holds of radio [R]: the hold names its radio in its type, so one radio's never stands in for the other's. */
@SingleOwner(owner = "edge/RadioSlot.kt")
internal sealed interface Holding<out R : NetworkKind.Radio> {
    data object NotHeld : Holding<Nothing>

    /** Held for as long as the caller keeps it. */
    class Held<out R : NetworkKind.Radio>(
        val hold: StandbyHold<R>,
        val watcher: Job,
    ) : Holding<R>

    /** Held since [since] only while the connection needs it: the path's answers are late, or this radio carries. */
    class Brief<out R : NetworkKind.Radio>(
        val hold: StandbyHold<R>,
        val watcher: Job,
        val since: Nanos,
        val until: Nanos,
        val worth: Worth,
    ) : Holding<R>

    /**
     * Let go: released once the connection took its [unpins]th let-go and no socket pinned to it is left, carrying or
     * beside the carrying one.
     */
    class Leaving<out R : NetworkKind.Radio>(
        val hold: StandbyHold<R>,
        val watcher: Job,
        val unpins: Long,
    ) : Holding<R>
}

/** Whether a brief hold has carried its connection. */
internal enum class Worth { Unused, Carried }

/** One radio of a client's [StandbyWatch], and what is held of it. The feed's coroutine only. */
@CallerSide
internal class RadioSlot<R : NetworkKind.Radio>(
    val radio: R,
) {
    var holding: Holding<R> = Holding.NotHeld
        private set

    fun holds(next: Holding<R>) {
        holding = next
    }

    /** [next] is held, and what was held before it is released after it. */
    fun replaces(next: Holding<R>) {
        val before = holding
        holding = next
        end(before)
    }

    /** What the radio attaches, as far as a move may use it: nothing once it is let go. */
    fun now(): StandbyNow =
        when (val h = holding) {
            is Holding.NotHeld, is Holding.Leaving -> StandbyNow.Unattached
            is Holding.Held -> h.hold.now()
            is Holding.Brief -> h.hold.now()
        }

    /** This radio carries the connection: a brief hold was worth it, told once. */
    fun carries(pace: ClaimPace) {
        val h = holding
        if (h !is Holding.Brief || h.worth == Worth.Carried) return
        holding = Holding.Brief(h.hold, h.watcher, h.since, h.until, Worth.Carried)
        pace.carried()
    }

    /** A brief hold that ends at [at] without having carried was needless. */
    fun needlessIfUnused(
        pace: ClaimPace,
        at: Nanos,
    ) {
        val h = holding
        if (h is Holding.Brief && h.worth == Worth.Unused) pace.needless(h.since, at)
    }

    /** What is held is let go with the connection's [unpins]th let-go. */
    fun leaves(unpins: Long) {
        holding =
            when (val h = holding) {
                is Holding.NotHeld -> h
                is Holding.Held -> Holding.Leaving(h.hold, h.watcher, unpins)
                is Holding.Brief -> Holding.Leaving(h.hold, h.watcher, unpins)
                is Holding.Leaving -> Holding.Leaving(h.hold, h.watcher, unpins)
            }
    }

    /**
     * A hold let go is released once [carried] says the connection took that let-go and no socket pinned to this radio is
     * left: neither the carrying one nor a second, such as a move quiche migrated that the loop has yet to promote.
     */
    fun settle(carried: Carried) {
        when (val h = holding) {
            is Holding.NotHeld, is Holding.Held, is Holding.Brief -> Unit
            is Holding.Leaving -> if (carried.unpins >= h.unpins && use(carried) == RadioUse.None) release()
        }
    }

    /** Releases what is held, if anything is: once. */
    fun release() {
        val before = holding
        holding = Holding.NotHeld
        end(before)
    }

    private fun end(held: Holding<R>) {
        val (hold, watcher) =
            when (held) {
                is Holding.NotHeld -> return
                is Holding.Held -> held.hold to held.watcher
                is Holding.Brief -> held.hold to held.watcher
                is Holding.Leaving -> held.hold to held.watcher
            }
        watcher.cancel()
        hold.release()
    }

    /** What the connection's sockets are pinned to of this radio. */
    fun use(carried: Carried): RadioUse =
        when {
            isOf(carried.pin) -> RadioUse.Carries
            isOf(carried.beside) -> RadioUse.Beside
            else -> RadioUse.None
        }

    private fun isOf(pin: SocketPin): Boolean =
        when (pin) {
            is SocketPin.Default -> false
            is SocketPin.Network -> radioOf(pin) == radio
        }
}

/** Whether a radio's network carries a connection, has a second socket beside the carrying one, or neither. */
internal enum class RadioUse { None, Beside, Carries }

/** The radio [pin] pins a socket to: a standby link is cellular unless it is Wi-Fi. */
internal fun radioOf(pin: SocketPin.Network): NetworkKind.Radio =
    when (val id = pin.id) {
        is NetworkId.Link -> radioOf(id.kind)
        is NetworkId.KindOnly -> radioOf(id.kind)
        is NetworkId.Unidentified -> NetworkKind.Cellular
    }

private fun radioOf(kind: NetworkKind): NetworkKind.Radio = if (kind == NetworkKind.Wifi) NetworkKind.Wifi else NetworkKind.Cellular
