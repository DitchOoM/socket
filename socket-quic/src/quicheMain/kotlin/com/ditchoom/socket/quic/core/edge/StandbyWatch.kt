package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.StandbyLink
import com.ditchoom.socket.quic.core.conn.Carried
import com.ditchoom.socket.quic.core.observe.CallerSide
import com.ditchoom.socket.quic.core.observe.SingleOwner
import com.ditchoom.socket.quic.core.path.PathNews
import com.ditchoom.socket.quic.core.path.Told
import com.ditchoom.socket.quic.core.udp.SocketPin
import com.ditchoom.socket.transport.NetworkId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Whether a client holds its standby link. */
@SingleOwner(owner = "edge/StandbyWatch.kt")
private sealed interface Holding {
    data object NotHeld : Holding

    class Held(
        val hold: StandbyHold,
        val watcher: Job,
    ) : Holding

    /**
     * Let go by the caller: released once the connection took its [unpins]th let-go and no socket pinned to it is left,
     * carrying or beside the carrying one.
     */
    class Leaving(
        val hold: StandbyHold,
        val watcher: Job,
        val unpins: Long,
    ) : Holding
}

/**
 * Which of a silence's moves was asked already: none, the default route's, or the standby link [id]'s; or none is owed,
 * as the carrying socket was reopened since ([Reopened]).
 */
@SingleOwner(owner = "edge/StandbyWatch.kt")
private sealed interface Latch {
    data object None : Latch

    class Default(
        val silence: Long,
    ) : Latch

    class Standby(
        val silence: Long,
        val id: NetworkId,
    ) : Latch

    /** Silence [silence] was of a socket a reopen replaced: the reopened one is judged afresh, so no move is asked for it. */
    class Reopened(
        val silence: Long,
    ) : Latch
}

/** What a silence asks of the feed: a move onto the standby link with [pin], the default route's rebind, or nothing. */
internal sealed interface Onto {
    data object DefaultRoute : Onto

    data object Nothing : Onto

    class Standby(
        val pin: SocketPin.Network,
    ) : Onto
}

/**
 * A client's standby link as its network feed holds it: the claim on the platform's link, taken while the caller asks
 * for [StandbyLink.KeepCellularReady] and released once, after [StandbyLink.OnDemand] once the connection took the
 * let-go and no socket pinned to it is left ([settle]), or at the feed's end; which move each silence asked, by silence and standby link ([Latch]); and the way back
 * ([returns]). Each ask of [door] is taken once, by its ticket. The feed's coroutine only.
 */
@CallerSide
internal class StandbyWatch(
    private val door: StandbyDoor,
    timer: FeedTimer,
) {
    private var holding: Holding = Holding.NotHeld

    /** The ticket of the last ask taken; asks are numbered from 1, so none was taken at 0. */
    private var applied = 0L
    private var latch: Latch = Latch.None

    /** How many let-gos were handed to the connection ([unpin]). */
    private var unpins = 0L
    val returns = ReturnSchedule(timer)

    /**
     * Takes the caller's last ask, if not taken yet: a hold is claimed for [StandbyLink.KeepCellularReady] on a
     * connection still open, its changes waking the feed through [wake]; [StandbyLink.OnDemand] has [target] give up a
     * move onto it not yet carrying, and lets it go once [settle] finds that taken.
     */
    fun take(
        scope: CoroutineScope,
        target: FeedTarget,
        wake: () -> Unit,
    ) {
        val open =
            when (door) {
                is StandbyDoor.Shut -> return
                is StandbyDoor.Open -> door
            }
        val ask = open.asks.read()
        if (ask.ticket == applied) return
        applied = ask.ticket
        when (ask.link) {
            is StandbyLink.KeepCellularReady ->
                when (val h = holding) {
                    is Holding.Held -> Unit
                    is Holding.Leaving -> holding = Holding.Held(h.hold, h.watcher)
                    is Holding.NotHeld ->
                        when (target.end()) {
                            is EdgeEnd.Ended -> Unit
                            is EdgeEnd.Open -> {
                                val hold = open.source.take()
                                holding = Holding.Held(hold, scope.launch { hold.changes.collect { wake() } })
                            }
                        }
                }
            is StandbyLink.OnDemand -> {
                latch = Latch.None
                unpin(target)
                when (val h = holding) {
                    is Holding.NotHeld -> Unit
                    is Holding.Held -> holding = Holding.Leaving(h.hold, h.watcher, unpins)
                    is Holding.Leaving -> holding = Holding.Leaving(h.hold, h.watcher, unpins)
                }
            }
        }
    }

    /**
     * What the silence [told] asks while [carried] carries. Onto the standby link while it is held and attached and
     * the default route carries, once per silence and standby link; else the default route's rebind, once per silence.
     * A standby link that detached, or attached as another network, since this silence asked for it is let go by
     * [target], and the silence is asked about again. A silence of a socket since reopened asks nothing.
     */
    fun onto(
        told: Told,
        carried: Carried,
        target: FeedTarget,
    ): Onto {
        val attached = attached()
        when (val l = latch) {
            is Latch.None, is Latch.Default, is Latch.Reopened -> Unit
            is Latch.Standby ->
                if (attached !is StandbyNow.Attached || attached.pin.id != l.id) {
                    latch = Latch.None
                    unpin(target)
                }
        }
        if (told.news !is PathNews.Silent) return Onto.Nothing
        val reopened = latch
        if (reopened is Latch.Reopened && reopened.silence == told.silences) return Onto.Nothing
        val onStandby =
            when (carried.pin) {
                is SocketPin.Network -> true
                is SocketPin.Default -> false
            }
        if (attached is StandbyNow.Attached && !onStandby) {
            return when (val l = latch) {
                is Latch.Standby -> if (l.silence == told.silences) Onto.Nothing else asked(told, attached)
                is Latch.None, is Latch.Default, is Latch.Reopened -> asked(told, attached)
            }
        }
        return when (val l = latch) {
            is Latch.Default -> if (l.silence == told.silences) Onto.Nothing else Onto.DefaultRoute
            is Latch.Standby -> if (l.silence == told.silences) Onto.Nothing else Onto.DefaultRoute
            is Latch.None, is Latch.Reopened -> Onto.DefaultRoute
        }
    }

    /** The default route's rebind was asked for silence [silence]. */
    fun rebound(silence: Long) {
        latch = Latch.Default(silence)
    }

    /** The carrying socket was asked to reopen while silence [silence] was the last declared: no move is owed for it. */
    fun reopened(silence: Long) {
        latch = Latch.Reopened(silence)
    }

    private fun asked(
        told: Told,
        attached: StandbyNow.Attached,
    ): Onto {
        latch = Latch.Standby(told.silences, attached.pin.id)
        return Onto.Standby(attached.pin)
    }

    /** What the standby link attaches now, for a hold the caller keeps. */
    private fun attached(): StandbyNow =
        when (val h = holding) {
            is Holding.NotHeld, is Holding.Leaving -> StandbyNow.Unattached
            is Holding.Held -> h.hold.now()
        }

    /** Has [target] give up every move onto the standby link not yet carrying, counted so [settle] knows it was taken. */
    private fun unpin(target: FeedTarget) {
        unpins++
        target.unpinned()
    }

    /**
     * A hold the caller let go is released once [carried] says the connection took that let-go and no socket pinned to
     * it is left: neither the carrying one nor a second, such as a move quiche migrated that the loop has yet to promote.
     */
    fun settle(carried: Carried) {
        val leaving =
            when (val h = holding) {
                is Holding.NotHeld, is Holding.Held -> return
                is Holding.Leaving -> h
            }
        if (carried.unpins < leaving.unpins) return
        when (carried.pin) {
            is SocketPin.Network -> return
            is SocketPin.Default -> Unit
        }
        when (carried.beside) {
            is SocketPin.Network -> Unit
            is SocketPin.Default -> release()
        }
    }

    /** Releases the hold, if one is held or leaving: once, at the feed's end or as [settle] lets it go. */
    fun release() {
        val (hold, watcher) =
            when (val h = holding) {
                is Holding.NotHeld -> return
                is Holding.Held -> h.hold to h.watcher
                is Holding.Leaving -> h.hold to h.watcher
            }
        holding = Holding.NotHeld
        watcher.cancel()
        hold.release()
    }
}

/** The socket a move onto the standby link binds: any address of [carrying]'s family, on a port of its own. */
internal fun standbyBind(carrying: PathKey): PathKey = PathKey(carrying.family, 0, 0L, 0L)
