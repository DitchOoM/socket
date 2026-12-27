package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.CallerSide
import com.ditchoom.io.loop.SingleOwner
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.StandbyLink
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.conn.Carried
import com.ditchoom.quic.quiche.core.path.Leave
import com.ditchoom.quic.quiche.core.path.PathNews
import com.ditchoom.quic.quiche.core.path.Told
import com.ditchoom.quic.quiche.core.udp.SocketPin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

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

    /** Asked when the path was [news]: one asked while its answer was only late is asked again once it is silent. */
    class Standby(
        val silence: Long,
        val id: NetworkId,
        val news: PathNews,
    ) : Latch

    /** Silence [silence] was of a socket a reopen replaced: the reopened one is judged afresh, so no move is asked for it. */
    class Reopened(
        val silence: Long,
    ) : Latch
}

/** Whether another network may be claimed for the episode of late answers or silence that stands. */
private sealed interface Claims {
    data object Open : Claims

    /** Episode [silence]'s claim was given back unused: none again until the next one, or news from the platform. */
    class GivenBack(
        val silence: Long,
    ) : Claims
}

/** What a silence asks of the feed: a move onto the standby link, the default route's rebind, or nothing. */
internal sealed interface Onto {
    data object DefaultRoute : Onto

    data object Nothing : Onto

    /** Onto the standby link with [pin], [beside] a default network that is no VPN. */
    class Standby(
        val pin: SocketPin.Network,
        val beside: DefaultRoute.Bare,
    ) : Onto
}

/**
 * A client's standby link as its network feed holds it: the claim on the platform's link, taken while the caller asks
 * for [StandbyLink.KeepCellularReady], or under [StandbyLink.OnDemand] once an answer is late ([reach]) until the
 * default route answers again ([relax]); and released once, after any other ask once the connection took the
 * let-go and no socket pinned to it is left ([settle]), or at the feed's end; which move each silence asked, by silence and standby link ([Latch]); and the way back
 * ([returns]). Each ask of [door] is taken once, by its ticket. The feed's coroutine only.
 */
@CallerSide
internal class StandbyWatch(
    private val door: StandbyDoor,
    private val timer: FeedTimer,
) {
    private val cellular = RadioSlot(NetworkKind.Cellular)
    private val wifi = RadioSlot(NetworkKind.Wifi)

    /** The ticket of the last ask taken; asks are numbered from 1, so none was taken at 0. */
    private var applied = 0L
    private var latch: Latch = Latch.None
    private var claims: Claims = Claims.Open

    /** The link the caller asked for last. */
    private var link: StandbyLink = StandbyLink.DefaultLinkOnly

    /** How many let-gos were handed to the connection ([unpin]). */
    private var unpins = 0L
    val returns = ReturnSchedule(timer)

    /**
     * Takes the caller's last ask, each once, beside the default network [route]: a hold is claimed for
     * [StandbyLink.KeepCellularReady] on a connection still open, its changes waking the feed through [wake]; any other
     * ask, and a [route] that is or may be a VPN, has [target] give up a move onto the standby link not yet carrying, and
     * lets the hold go once [settle] finds that taken. A link the caller keeps is held again once the VPN is gone.
     */
    fun take(
        route: DefaultRoute,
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
        if (ask.ticket != applied) {
            applied = ask.ticket
            link = ask.link
            when (ask.link) {
                is StandbyLink.KeepCellularReady -> Unit
                is StandbyLink.OnDemand, is StandbyLink.OnDemandNotRoaming, is StandbyLink.DefaultLinkOnly -> letGo(target)
            }
        }
        when (route) {
            is DefaultRoute.Bare ->
                when (link) {
                    is StandbyLink.KeepCellularReady ->
                        when (val source = open.source) {
                            is StandbySource.Holdable -> keep(source, route, scope, target, wake)
                            // Refused at the connect and at a change ([StandbyDoor.change]).
                            is StandbySource.Claimable -> Unit
                        }
                    is StandbyLink.OnDemand, is StandbyLink.OnDemandNotRoaming, is StandbyLink.DefaultLinkOnly -> Unit
                }
            is DefaultRoute.Tunnel, is DefaultRoute.Unnamed -> if (usable(cellular) || usable(wifi)) letGo(target)
        }
    }

    private fun usable(slot: RadioSlot<*>): Boolean =
        when (slot.holding) {
            is Holding.Held, is Holding.Brief -> true
            is Holding.NotHeld, is Holding.Leaving -> false
        }

    /**
     * Cellular is held for as long as the caller keeps it, by a claim without a limit: one made for a late answer, or let
     * go before, is replaced by it, and released only then, so the network stays. Wi-Fi held for a late answer stays a hold
     * of its own.
     */
    private fun keep(
        source: StandbySource.Holdable,
        route: DefaultRoute.Bare,
        scope: CoroutineScope,
        target: FeedTarget,
        wake: () -> Unit,
    ) {
        when (cellular.holding) {
            is Holding.Held -> return
            is Holding.Leaving, is Holding.Brief, is Holding.NotHeld -> Unit
        }
        when (target.end()) {
            is EdgeEnd.Ended -> return
            is EdgeEnd.Open -> Unit
        }
        val hold = source.keep(route)
        cellular.replaces(Holding.Held(hold, watching(scope, hold, wake)))
    }

    private fun letGo(target: FeedTarget) {
        latch = Latch.None
        unpin(target)
        cellular.leaves(unpins)
        wifi.leaves(unpins)
    }

    private fun watching(
        scope: CoroutineScope,
        hold: StandbyHold<*>,
        wake: () -> Unit,
    ): Job = scope.launch { hold.changes.collect { wake() } }

    /**
     * The path does not answer in time, as [told] says: a network of another radio than [on]'s is claimed beside the
     * default network [route] for as long as that lasts, unless the caller asks for none. None is while [route] is a VPN,
     * nor offline, as in airplane mode, when the platform names a network once it has one, nor while it holds the app back,
     * nor when the user is known to forbid that radio's network ([StandbySource.Claimable.useAhead]). An answer that is only
     * late claims no more often than [ClaimPace] allows; a silent path always may. Nothing is claimed that the connection
     * could not move onto ([Leave]).
     */
    fun reach(
        told: Told,
        route: DefaultRoute,
        on: NetworkId,
        scope: CoroutineScope,
        target: FeedTarget,
        wake: () -> Unit,
    ) {
        when (told.news) {
            is PathNews.Answering, is PathNews.Unheard -> return
            is PathNews.Late, is PathNews.Silent -> if (told.leave == Leave.Impossible) return
        }
        val beside =
            when (route) {
                is DefaultRoute.Tunnel, is DefaultRoute.Unnamed, is DefaultRoute.Offline, is DefaultRoute.HeldBack -> return
                is DefaultRoute.Link -> route
            }
        when (val c = claims) {
            is Claims.Open -> Unit
            is Claims.GivenBack -> if (c.silence == told.silences) return
        }
        val open =
            when (door) {
                is StandbyDoor.Shut -> return
                is StandbyDoor.Open -> door
            }
        when (link) {
            is StandbyLink.KeepCellularReady, is StandbyLink.DefaultLinkOnly -> return
            is StandbyLink.OnDemand, is StandbyLink.OnDemandNotRoaming -> Unit
        }
        if (waits(told.news, on)) return
        when (told.news) {
            is PathNews.Answering, is PathNews.Unheard, is PathNews.Silent -> Unit
            is PathNews.Late -> if (open.source.pace.lateClaim(timer.sleepless()) == LateClaim.Paused) return
        }
        val slot = slotFor(target.carried.read(), on)
        if (slot.holding is Holding.Brief) return
        if (link.takes(open.source.useAhead(slot.radio)) == MayMove.No) {
            claims = Claims.GivenBack(told.silences)
            return
        }
        claim(slot, open.source, beside, scope, target, wake)
    }

    /**
     * Whether an answer over [on] that is only late asks nothing yet: the network was back after a [Stop.Short] since it was last left, so
     * its next stop is likely one too, and is waited out until the path is silent.
     */
    private fun waits(
        news: PathNews,
        on: NetworkId,
    ): Boolean = news is PathNews.Late && returns.lastStop(on) == Stop.Short

    private fun <R : NetworkKind.Radio> claim(
        slot: RadioSlot<R>,
        source: StandbySource.Claimable,
        beside: DefaultRoute.Bare,
        scope: CoroutineScope,
        target: FeedTarget,
        wake: () -> Unit,
    ) {
        when (val h = slot.holding) {
            is Holding.Held, is Holding.Brief -> Unit
            is Holding.Leaving -> {
                h.watcher.cancel()
                slot.holds(brief(scope, h.hold, wake))
            }
            is Holding.NotHeld ->
                when (target.end()) {
                    is EdgeEnd.Ended -> Unit
                    is EdgeEnd.Open -> slot.holds(brief(scope, source.claim(beside, slot.radio), wake))
                }
        }
    }

    /** The radio a pinned connection is on, else the one beside the network [on]: Wi-Fi beside cellular, cellular beside any other. */
    private fun slotFor(
        carried: Carried,
        on: NetworkId,
    ): RadioSlot<*> {
        val radio =
            when (val pin = carried.pin) {
                is SocketPin.Network -> radioOf(pin)
                is SocketPin.Default ->
                    if (on is NetworkId.Link &&
                        on.kind == NetworkKind.Cellular
                    ) {
                        NetworkKind.Wifi
                    } else {
                        NetworkKind.Cellular
                    }
            }
        return when (radio) {
            is NetworkKind.Cellular -> cellular
            is NetworkKind.Wifi -> wifi
        }
    }

    /**
     * A claim on [hold] that wakes the feed at its changes, and when its time is up. Its time runs on while the device sleeps
     * or the app is suspended, so a claim made before is given back at the first input after.
     */
    private fun <R : NetworkKind.Radio> brief(
        scope: CoroutineScope,
        hold: StandbyHold<R>,
        wake: () -> Unit,
    ): Holding.Brief<R> {
        val since = timer.sleepless()
        val wakeAt = timer.now() + CLAIM_LIMIT_NANOS
        val watcher =
            scope.launch {
                launch {
                    timer.until(wakeAt)
                    wake()
                }
                hold.changes.collect { wake() }
            }
        return Holding.Brief(hold, watcher, since, since + CLAIM_LIMIT_NANOS, Worth.Unused)
    }

    /** The platform names something else than before: a claim given back may be made again. */
    fun renewed() {
        claims = Claims.Open
    }

    /**
     * A brief hold ends once the default route answers again and no socket is pinned to it; at once when the network it
     * brought may not be moved onto, or the platform holds the app back ([route]); or at [CLAIM_LIMIT_NANOS] if it does
     * not carry by then, whether no network came or it answers no better: [target] gives up the move onto it.
     */
    fun relax(
        told: Told,
        carried: Carried,
        route: DefaultRoute,
        target: FeedTarget,
    ) {
        val pace =
            when (door) {
                is StandbyDoor.Shut -> return
                is StandbyDoor.Open -> door.source.pace
            }
        relax(cellular, told, carried, route, pace, target)
        relax(wifi, told, carried, route, pace, target)
    }

    private fun relax(
        slot: RadioSlot<*>,
        told: Told,
        carried: Carried,
        route: DefaultRoute,
        pace: ClaimPace,
        target: FeedTarget,
    ) {
        val brief =
            when (val h = slot.holding) {
                is Holding.NotHeld, is Holding.Held, is Holding.Leaving -> return
                is Holding.Brief -> h
            }
        val use = slot.use(carried)
        if (use == RadioUse.Carries) return slot.carries(pace)
        // One that carried and is left again ends as the default route answers: the wait for a network is over.
        val expired = brief.worth == Worth.Unused && timer.sleepless() >= brief.until
        val refused =
            when (val now = brief.hold.now()) {
                is StandbyNow.Unattached -> false
                is StandbyNow.Attached -> link.takes(now.terms) == MayMove.No
            }
        when {
            told.news is PathNews.Answering -> {
                if (use == RadioUse.Beside) return
                latch = Latch.None
            }
            expired || refused || route is DefaultRoute.HeldBack -> claims = Claims.GivenBack(told.silences)
            else -> return
        }
        slot.needlessIfUnused(pace, timer.sleepless())
        when (use) {
            RadioUse.None -> slot.release()
            RadioUse.Beside, RadioUse.Carries -> {
                unpin(target)
                slot.leaves(unpins)
            }
        }
    }

    /**
     * What the silence [told] asks while [carried] carries on the network [on] and the default network is [route], or an
     * answer that is late, which asks the standby link alone. Never the standby link while [route] is, or may be, a VPN.
     * Onto the standby link while it is held and attached and the default route carries, once per silence and standby
     * link; else the default route's rebind, once per silence. A standby link that detached, or attached as another
     * network, since this silence asked for it is let go by [target], and the silence is asked about again. A silence of
     * a socket since reopened asks nothing.
     */
    fun onto(
        told: Told,
        carried: Carried,
        route: DefaultRoute,
        on: NetworkId,
        target: FeedTarget,
    ): Onto {
        val attached = attached(carried, on)
        when (val l = latch) {
            is Latch.None, is Latch.Default, is Latch.Reopened -> Unit
            is Latch.Standby ->
                if (attached !is StandbyNow.Attached || attached.pin.id != l.id) {
                    latch = Latch.None
                    unpin(target)
                }
        }
        when (told.news) {
            is PathNews.Answering, is PathNews.Unheard -> return Onto.Nothing
            is PathNews.Late, is PathNews.Silent -> if (waits(told.news, on)) return Onto.Nothing
        }
        val reopened = latch
        if (reopened is Latch.Reopened && reopened.silence == told.silences) return Onto.Nothing
        val onStandby =
            when (carried.pin) {
                is SocketPin.Network -> true
                is SocketPin.Default -> false
            }
        if (route is DefaultRoute.Bare && attached is StandbyNow.Attached && !onStandby) {
            return when (val l = latch) {
                is Latch.Standby -> if (l.silence == told.silences && l.news === told.news) Onto.Nothing else asked(told, attached, route)
                is Latch.None, is Latch.Default, is Latch.Reopened -> asked(told, attached, route)
            }
        }
        // Another network is asked early, never a fresh port on the same one: that waits for the silence.
        if (told.news is PathNews.Late) return Onto.Nothing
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
        beside: DefaultRoute.Bare,
    ): Onto {
        latch = Latch.Standby(told.silences, attached.pin.id, told.news)
        return Onto.Standby(attached.pin, beside)
    }

    /** What the standby link attaches now that the connection may move onto; the default route's own network is no other one. */
    private fun attached(
        carried: Carried,
        on: NetworkId,
    ): StandbyNow =
        when (val now = slotFor(carried, on).now()) {
            is StandbyNow.Unattached -> now
            is StandbyNow.Attached ->
                if (link.takes(now.terms) == MayMove.No || (carried.pin is SocketPin.Default && now.pin.id == on)) {
                    StandbyNow.Unattached
                } else {
                    now
                }
        }

    /** Has [target] give up every move onto the standby link not yet carrying, counted so [settle] knows it was taken. */
    private fun unpin(target: FeedTarget) {
        unpins++
        target.unpinned()
    }

    /** Releases what was let go, once [carried] says nothing uses it any more ([RadioSlot.settle]). */
    fun settle(carried: Carried) {
        cellular.settle(carried)
        wifi.settle(carried)
    }

    /** Releases what is held: at the feed's end. */
    fun release() {
        when (door) {
            is StandbyDoor.Shut -> Unit
            is StandbyDoor.Open -> {
                cellular.needlessIfUnused(door.source.pace, timer.sleepless())
                wifi.needlessIfUnused(door.source.pace, timer.sleepless())
            }
        }
        cellular.release()
        wifi.release()
    }
}

/** The socket a move onto the standby link binds: any address of [carrying]'s family, on a port of its own. */
internal fun standbyBind(carrying: PathKey): PathKey = PathKey(carrying.family, 0, 0L, 0L)

/** The network [carried] carries on: its own, or the one the platform [named] while its socket has none yet. */
internal fun networkOf(
    carried: Carried,
    named: NetworkId,
): NetworkId = if (carried.network is NetworkId.Unidentified) named else carried.network

/**
 * How long another network is waited for: 30 s. Mobile data switched on is usable after 1.0 to 2.3 s (11 times on one
 * phone), and once took 22 s on a walk.
 */
internal const val CLAIM_LIMIT_NANOS = 30_000_000_000L
