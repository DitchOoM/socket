package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.loop.CallerSide
import com.ditchoom.io.loop.SingleOwner
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.quiche.anyOfItsFamily
import com.ditchoom.quic.quiche.core.conn.Carried
import com.ditchoom.quic.quiche.core.path.Leave
import com.ditchoom.quic.quiche.core.path.PathNews
import com.ditchoom.quic.quiche.core.path.Told
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.network.DefaultRoute
import com.ditchoom.transport.network.HoldWatcherOn
import com.ditchoom.transport.network.PathAnswers
import com.ditchoom.transport.network.RadioUse
import com.ditchoom.transport.network.Settled
import com.ditchoom.transport.network.StandbyClaims
import com.ditchoom.transport.network.StandbyFacts
import com.ditchoom.transport.network.StandbyNow
import kotlinx.coroutines.CoroutineScope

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

/** Whether a standby link can be held for a client, and what is held for it. */
private sealed interface Standby {
    data object None : Standby

    /** As the caller [asks], by [claims]. */
    class Held(
        val asks: StandbyAsks,
        val claims: StandbyClaims,
    ) : Standby
}

/**
 * A client's standby link as its network feed holds it. When another network is asked for and given back is [StandbyClaims]'s to say, as for every
 * other protocol of the process; what is QUIC's is here: how the path answers ([factsOf]), which move each silence asked, by silence and standby link
 * ([Latch]), and the way back ([returns]). Each ask of [target]'s door is taken once, by its ticket; what changes about a claimed network wakes the
 * feed through [wake], from a coroutine of [scope]. The feed's coroutine only.
 */
@CallerSide
internal class StandbyWatch(
    private val target: FeedTarget,
    private val timer: FeedTimer,
    scope: CoroutineScope,
    wake: () -> Unit,
) {
    private val standby: Standby =
        when (val door = target.standby) {
            is StandbyDoor.Shut -> Standby.None
            is StandbyDoor.Open ->
                Standby.Held(
                    door.asks,
                    StandbyClaims(
                        door.source,
                        HoldWatcherOn(scope, SleeplessOf(timer), wake),
                        SleeplessOf(timer),
                        ::unpin,
                    ),
                )
        }

    /** The ticket of the last ask taken; asks are numbered from 1, so none was taken at 0. */
    private var applied = 0L
    private var latch: Latch = Latch.None

    /** How many let-gos were handed to the connection ([unpin]). */
    private var unpins = 0L
    val returns = ReturnSchedule(timer)

    /**
     * Takes the caller's last ask, each once, beside the default network [route]: a hold is claimed for
     * [StandbyLink.KeepCellularReady] on a connection still open; any other ask, and a [route] that is or may be a VPN, has the connection give up a
     * move onto the standby link not yet carrying, and lets the hold go once [settle] finds that taken.
     */
    fun take(route: DefaultRoute) {
        val held =
            when (standby) {
                is Standby.None -> return
                is Standby.Held -> standby
            }
        val ask = held.asks.read()
        if (ask.ticket != applied) {
            applied = ask.ticket
            held.claims.wants(ask.link)
            when (ask.link) {
                is StandbyLink.KeepCellularReady -> Unit
                is StandbyLink.OnDemand, is StandbyLink.OnDemandNotRoaming, is StandbyLink.DefaultLinkOnly -> latch = Latch.None
            }
        }
        when (target.end()) {
            is EdgeEnd.Ended -> Unit
            is EdgeEnd.Open -> if (held.claims.over(route) == Settled.GivenBack) latch = Latch.None
        }
    }

    /** Another radio's network is asked for if the path does not answer in time, as [told] says ([StandbyClaims.ask]). */
    fun reach(
        told: Told,
        carried: Carried,
        route: DefaultRoute,
        on: NetworkId,
    ) {
        when (standby) {
            is Standby.None -> Unit
            is Standby.Held ->
                when (target.end()) {
                    is EdgeEnd.Ended -> Unit
                    is EdgeEnd.Open -> standby.claims.ask(factsOf(told, carried, route, on))
                }
        }
    }

    /** What the claims are told: a path that could not be left, or whose stop is waited out, asks for nothing. */
    private fun factsOf(
        told: Told,
        carried: Carried,
        route: DefaultRoute,
        on: NetworkId,
    ): StandbyFacts {
        val path =
            when (told.news) {
                is PathNews.Answering -> PathAnswers.InTime
                is PathNews.Unheard -> PathAnswers.Unsettled(told.silences)
                is PathNews.Late, is PathNews.Silent ->
                    when {
                        told.leave == Leave.Impossible || waits(told.news, on) -> PathAnswers.Unsettled(told.silences)
                        told.news is PathNews.Late -> PathAnswers.Late(told.silences)
                        else -> PathAnswers.Silent(told.silences)
                    }
            }
        return StandbyFacts(path, route, on, carried.useOf(NetworkKind.Cellular), carried.useOf(NetworkKind.Wifi), carried.unpins)
    }

    /**
     * Whether an answer over [on] that is only late asks nothing yet: the network was back after a [Stop.Short] since it was last left, so
     * its next stop is likely one too, and is waited out until the path is silent.
     */
    private fun waits(
        news: PathNews,
        on: NetworkId,
    ): Boolean = news is PathNews.Late && returns.lastStop(on) == Stop.Short

    /** The platform names something else than before: a claim given back may be made again. */
    fun renewed() {
        when (standby) {
            is Standby.None -> Unit
            is Standby.Held -> standby.claims.renewed()
        }
    }

    /**
     * What the silence [told] asks while [carried] carries on the network [on] and the default network is [route], or an
     * answer that is late, which asks the standby link alone. Never the standby link while [route] is, or may be, a VPN.
     * Onto the standby link while it is held and attached and the default route carries, once per silence and standby
     * link; else the default route's rebind, once per silence. A standby link that detached, or attached as another
     * network, since this silence asked for it is let go, and the silence is asked about again. A silence of
     * a socket since reopened asks nothing.
     */
    fun onto(
        told: Told,
        carried: Carried,
        route: DefaultRoute,
        on: NetworkId,
    ): Onto {
        val attached =
            when (standby) {
                is Standby.None -> StandbyNow.Unattached
                is Standby.Held -> standby.claims.attached(factsOf(told, carried, route, on))
            }
        when (val l = latch) {
            is Latch.None, is Latch.Default, is Latch.Reopened -> Unit
            is Latch.Standby ->
                if (attached !is StandbyNow.Attached || attached.network != l.id) {
                    latch = Latch.None
                    unpin()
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
        latch = Latch.Standby(told.silences, attached.network, told.news)
        return Onto.Standby(SocketPin.Network(attached.network, attached.binding), beside)
    }

    /** Has the connection give up every move onto the standby link not yet carrying, counted so [settle] knows it was taken. */
    private fun unpin(): Long {
        unpins++
        target.unpinned()
        return unpins
    }

    /** Releases what is needed no more ([StandbyClaims.settle]), as [look] finds the connection, the default network being [route] and the carrying one [on]. */
    fun settle(
        look: Look,
        route: DefaultRoute,
        on: NetworkId,
    ) {
        val settled =
            when (standby) {
                is Standby.None -> Settled.Unchanged
                is Standby.Held -> standby.claims.settle(factsOf(look.told, look.carried, route, on))
            }
        // The default route answers: the move that was asked for its silence is no longer wanted.
        if (settled == Settled.GivenBack && look.told.news is PathNews.Answering) latch = Latch.None
    }

    /** Releases what is held: at the feed's end. */
    fun release() {
        when (standby) {
            is Standby.None -> Unit
            is Standby.Held -> standby.claims.release()
        }
    }
}

/** The time [timer] reads that runs on while the device sleeps, as the claims read it. */
private class SleeplessOf(
    private val timer: FeedTimer,
) : Clock {
    override fun now(): Nanos = Nanos(timer.sleepless().value)

    override suspend fun sleepUntil(time: Nanos) = timer.until(timer.now() + (time.raw - now().raw))
}

/** What the connection's sockets do with [radio]'s network. */
private fun Carried.useOf(radio: NetworkKind.Radio): RadioUse =
    when {
        pin.isOn(radio) -> RadioUse.Carries
        beside.isOn(radio) -> RadioUse.Beside
        else -> RadioUse.None
    }

/** A standby link is cellular unless it is Wi-Fi. */
private fun SocketPin.isOn(radio: NetworkKind.Radio): Boolean =
    when (this) {
        is SocketPin.Default -> false
        is SocketPin.Network ->
            when (radio) {
                is NetworkKind.Wifi -> id.isWifi()
                is NetworkKind.Cellular -> !id.isWifi()
            }
    }

private fun NetworkId.isWifi(): Boolean =
    when (this) {
        is NetworkId.Link -> kind == NetworkKind.Wifi
        is NetworkId.KindOnly -> kind == NetworkKind.Wifi
        is NetworkId.Unidentified -> false
    }

/** The socket a move onto the standby link binds: any address of [carrying]'s family, on a port of its own. */
internal fun standbyBind(carrying: PeerKey): PeerKey = carrying.anyOfItsFamily()

/** The network [carried] carries on: its own, or the one the platform [named] while its socket has none yet. */
internal fun networkOf(
    carried: Carried,
    named: NetworkId,
): NetworkId = if (carried.network is NetworkId.Unidentified) named else carried.network
