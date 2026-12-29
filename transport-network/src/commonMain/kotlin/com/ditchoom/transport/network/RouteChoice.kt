@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.address.AroundVpn
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkState
import com.ditchoom.network.networkId
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.after
import com.ditchoom.transport.BesideDefault
import com.ditchoom.transport.InternalSocketApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/** Whether a protocol goes to another route by itself. */
@InternalSocketApi
enum class Turn {
    /** It does, and may take that back until it is there. */
    OnMyOwn,

    /** It offers to its peer that both go: an offer that went out is not taken back because the old route answers. */
    ByOffer,
}

/** How a protocol paces what a [RouteChoice] orders. */
@InternalSocketApi
class RoutePauses(
    /** The first wait before the platform's route is tried again from a network beside it; each try doubles it, to [longestReturn]. */
    internal val firstReturn: Duration,
    internal val longestReturn: Duration,
    /** The longest first wait: a route that was returned to and did not hold is tried ever later. */
    internal val longestFirstReturn: Duration,
    /** How long a route must hold after a return to be tried at the first wait again. */
    internal val holdDown: Duration,
    /** A route back within this was away for a short stop. */
    internal val shortStop: Duration,
    /** How long a route must carry after a short stop to be one that works. */
    internal val held: Duration,
    /** The least time between two questions for what the platform says. */
    internal val hintsApart: Duration,
)

/** Which network an end of ours that carries is on, as its route counts. */
@InternalSocketApi
enum class Seat {
    /** Wherever the platform's default route leads. */
    Platform,

    /** On a network taken beside it, whatever the platform names. */
    Beside,
}

/** What carries: our [end], one more for each that carried, [on] a network. */
@InternalSocketApi
class CarryingEnd(
    val end: Long,
    val on: NetworkId,
    val seat: Seat,
)

/** What a protocol and its platform tell a [RouteChoice]. */
@InternalSocketApi
sealed interface RouteEvent {
    /** One look at the connection: what [carrier] carries and how it [answers], while the platform's network is [system]. */
    class Look(
        val carrier: CarryingEnd,
        val answers: PathAnswers,
        val system: NetworkState,
    ) : RouteEvent

    /** The networks beside the platform's that could carry now, the best first. */
    class Beside(
        val networks: List<NetworkId>,
    ) : RouteEvent

    /** Networks beside the platform's are asked for no more, or were given back: nothing is owed to a stop for them. */
    data object BesideGivenBack : RouteEvent

    /** The platform's route was looked for while [end] carried: it leads [where]. */
    class Found(
        val end: Long,
        val where: RouteLeads,
    ) : RouteEvent

    /** [end], which began to carry after the last [Found] or [Arrived], was compared with the platform's route: that leads [where]. Nothing is ordered for it. */
    class Arrived(
        val end: Long,
        val where: RouteLeads,
    ) : RouteEvent

    /** The protocol did what [RouteOrder.Renew] asked for stop [stop]. */
    @Value
    class Renewed(
        val stop: Long,
    ) : RouteEvent

    /** The end that stopped for the [stop]th time was replaced by one on another network at its address: that stop is over. */
    @Value
    class Replaced(
        val stop: Long,
    ) : RouteEvent

    /** The platform said something of its network, whether or not it named another. */
    data object Hint : RouteEvent

    /** Time went by. */
    data object Time : RouteEvent
}

/** Where the platform's route leads, seen from what carries. */
@InternalSocketApi
enum class RouteLeads {
    /** Over the end that carries. */
    Here,

    /** Over another. */
    Elsewhere,
}

/** What a protocol is to do. How it does it, by an id and a question or by an offer, is its own. */
@InternalSocketApi
sealed interface RouteOrder {
    data object Nothing : RouteOrder

    /** Go to [network] beside the platform's: what carries stopped answering, or its answer is only late ([PathAnswers.Late]) and going costs no more than a try. */
    @Value
    class CarryBeside(
        val network: NetworkId,
    ) : RouteOrder

    /** Go to where the platform's route leads. */
    @Value
    class CarryHome(
        val why: Homeward,
    ) : RouteOrder

    /** A new end on the platform's route, as nothing else is there to go to. Ordered again until [RouteEvent.Renewed]. */
    @Value
    class Renew(
        val stop: Long,
    ) : RouteOrder

    /** Give up what was ordered elsewhere: the platform's route leads over what carries again. */
    data object Stay : RouteOrder

    /** Give up going to a network that is no more. */
    data object Drop : RouteOrder

    /** Ask a question over what carries now. */
    data object Ask : RouteOrder
}

/** Why the platform's route is to carry. */
@InternalSocketApi
enum class Homeward {
    /** The platform's route leads elsewhere than before. */
    Named,

    /** A network beside it carries, and it may work again: worth going only if it answers in time. */
    WayBack,
}

/** When a [RouteChoice] wants to hear of the time. */
@InternalSocketApi
sealed interface RouteWake {
    data object Never : RouteWake

    @Value
    class At(
        val time: Nanos,
    ) : RouteWake
}

/** One route of a connection and what is done with it. */
@InternalSocketApi
class RouteOnNetwork(
    val network: NetworkId,
    val part: RoutePart,
)

/** What a route is to its connection now. */
@InternalSocketApi
sealed interface RoutePart {
    /** It carries, and answers as [answers] says. */
    @Value
    class Carries(
        val answers: PathAnswers,
    ) : RoutePart

    /** The connection was sent there, and is not there yet. */
    data object Tested : RoutePart

    /** The connection could be sent there. */
    data object Ready : RoutePart

    /** It was left, and is tried again at [due]. */
    @Value
    class Left(
        val due: Nanos,
    ) : RoutePart
}

/**
 * Which of a connection's routes carries, which is tried and when, and when the connection goes back: one end of ours on one network is a route.
 * The platform's default route is one, wherever it leads; networks beside it are the others. It is told what is so ([on]) and answers with one
 * order, and [next] says what a route that stopped answering asks for. It moves nothing itself, holds no radio ([StandbyClaims] does) and
 * reads no clock.
 *
 * - A stop is answered once by each: a network beside the platform's if there is one, asked again when a late answer becomes a silence, else a
 *   new end on the platform's route. An answer that is only late asks for no new end, and is waited out on a route whose last stop was short.
 * - Nothing goes beside a VPN, or a network that may be one, unless [around] allows it: what the connection sends belongs there.
 * - From a network beside, the platform's route is tried again after pauses that double. One that was returned to and did not hold is tried
 *   later each time, unless it only stops now and then.
 * - What the platform says of its network is a hint: it asks a question, and at most one each [RoutePauses.hintsApart].
 *
 * One owner calls it, one call at a time.
 */
@InternalSocketApi
class RouteChoice(
    private val pauses: RoutePauses,
    private val turn: Turn,
    private val spread: Spread,
    private val around: AroundVpn,
    first: CarryingEnd,
    system: NetworkState,
) {
    private var carrier = first
    private var answers: PathAnswers = PathAnswers.InTime
    private var system = system
    private var beside: List<NetworkId> = emptyList()
    private var asked: Asked = Asked.Nothing
    private var home = Home(first.end, RouteLeads.Here)
    private var back: Back = Back.Idle
    private var hints: Hints = Hints.Ready

    /** What was ordered for a stop. */
    private sealed interface Asked {
        data object Nothing : Asked

        class NewEnd(
            val stop: Long,
        ) : Asked

        /** [at] is how the route stood then: an order for a late answer is given again for the silence. */
        class Beside(
            val network: NetworkId,
            val at: PathAnswers.Stopped,
        ) : Asked

        class Over(
            val stop: Long,
        ) : Asked
    }

    /** Where the platform's route was last found to lead, while [end] carried. */
    private class Home(
        val end: Long,
        val where: RouteLeads,
    )

    private sealed interface Back {
        data object Idle : Back

        /** A network beside the platform's carries: its route, left at [left], is tried at [due], the [step]th time. */
        class Parked(
            val step: Int,
            val due: Nanos,
            val system: NetworkState,
            val left: Nanos,
        ) : Back

        /** Back since [since] on the platform's route over [on]. Left again before [until] it is tried first after the [resumeAt]th wait. */
        class Returned(
            val resumeAt: Int,
            val since: Nanos,
            val until: Nanos,
            val on: NetworkId,
            val stop: Stop,
        ) : Back
    }

    private enum class Stop { Short, Long }

    private sealed interface Hints {
        data object Ready : Hints

        class Resting(
            val until: Nanos,
        ) : Hints

        class Owed(
            val at: Nanos,
        ) : Hints
    }

    /** Whether what carries was never compared with where the platform's route leads: it began to carry after the last [RouteEvent.Found]. */
    val isUnjudged: Boolean get() = carrier.seat == Seat.Platform && carrier.end != home.end

    /** Where the platform's route was last found to lead. */
    val homeIs: RouteLeads get() = home.where

    /** What [now] brings: what is so first ([RouteEvent.Look]), then what happened. */
    fun on(
        now: Nanos,
        event: RouteEvent,
    ): RouteOrder =
        when (event) {
            is RouteEvent.Look -> looked(now, event)
            is RouteEvent.Beside -> besideIs(event.networks)
            is RouteEvent.BesideGivenBack -> RouteOrder.Nothing.also { asked = Asked.Nothing }
            is RouteEvent.Found -> found(event)
            is RouteEvent.Arrived -> RouteOrder.Nothing.also { home = Home(event.end, event.where) }
            is RouteEvent.Renewed -> RouteOrder.Nothing.also { asked = Asked.NewEnd(event.stop) }
            is RouteEvent.Replaced -> RouteOrder.Nothing.also { asked = Asked.Over(event.stop) }
            is RouteEvent.Hint -> hinted(now)
            is RouteEvent.Time -> passed(now)
        }

    private fun looked(
        now: Nanos,
        look: RouteEvent.Look,
    ): RouteOrder {
        carrier = look.carrier
        answers = look.answers
        system = look.system
        back = backAt(now)
        val owed = hints
        if (answers is PathAnswers.InTime && owed is Hints.Owed) hints = Hints.Resting(owed.at)
        return RouteOrder.Nothing
    }

    private fun besideIs(networks: List<NetworkId>): RouteOrder {
        beside = networks
        val was = asked
        if (was !is Asked.Beside || was.network in networks) return RouteOrder.Nothing
        asked = Asked.Nothing
        return RouteOrder.Drop
    }

    private fun found(at: RouteEvent.Found): RouteOrder {
        val was = home.where
        home = Home(at.end, at.where)
        return when (at.where) {
            RouteLeads.Elsewhere -> RouteOrder.CarryHome(Homeward.Named)
            RouteLeads.Here -> if (was == RouteLeads.Elsewhere && turn == Turn.OnMyOwn) stays() else RouteOrder.Nothing
        }
    }

    /** What was on its way is given up, a move for a stop too: a stop that stands is asked about again. */
    private fun stays(): RouteOrder {
        if (asked is Asked.Beside) asked = Asked.Nothing
        return RouteOrder.Stay
    }

    /** What a route that stopped answering asks for now. */
    fun next(): RouteOrder {
        val stopped =
            when (val now = answers) {
                is PathAnswers.InTime, is PathAnswers.Unsettled -> return RouteOrder.Nothing
                is PathAnswers.Late -> if (isWaitedOut()) return RouteOrder.Nothing else now
                is PathAnswers.Silent -> now
            }
        val was = asked
        if (was is Asked.Over && was.stop == stopped.stop) return RouteOrder.Nothing
        if (carrier.seat == Seat.Platform && beside.isNotEmpty() && around.beside(defaultRouteOf(system)) is BesideDefault.May) {
            if (was is Asked.Beside && was.at == stopped) return RouteOrder.Nothing
            val to = beside.first()
            asked = Asked.Beside(to, stopped)
            return RouteOrder.CarryBeside(to)
        }
        // A new end on the same route waits for the silence.
        if (stopped is PathAnswers.Late) return RouteOrder.Nothing
        val answered =
            when (was) {
                is Asked.Nothing, is Asked.Over -> false
                is Asked.NewEnd -> was.stop == stopped.stop
                is Asked.Beside -> was.at.stop == stopped.stop
            }
        return if (answered) RouteOrder.Nothing else RouteOrder.Renew(stopped.stop)
    }

    /** How the route answers, for whoever asks for another network because of it: a late answer that is waited out asks for none. */
    fun answersFor(now: PathAnswers): PathAnswers = if (now is PathAnswers.Late && isWaitedOut()) PathAnswers.Unsettled(now.stop) else now

    /** The route's last stop was short, so this one likely is: it is waited out until the route is silent. */
    private fun isWaitedOut(): Boolean {
        val was = back
        return was is Back.Returned && was.on == carrier.on && was.stop == Stop.Short
    }

    private fun hinted(now: Nanos): RouteOrder {
        if (answers is PathAnswers.InTime) return RouteOrder.Nothing
        return when (val was = hints) {
            is Hints.Ready -> asks(now)
            is Hints.Owed -> RouteOrder.Nothing
            is Hints.Resting ->
                if (now.raw >= was.until.raw) {
                    asks(now)
                } else {
                    hints = Hints.Owed(was.until)
                    RouteOrder.Nothing
                }
        }
    }

    private fun asks(now: Nanos): RouteOrder {
        hints = Hints.Resting(now.after(pauses.hintsApart))
        return RouteOrder.Ask
    }

    /** What fell due by [now], one order a call: until it answers [RouteOrder.Nothing]. */
    private fun passed(now: Nanos): RouteOrder {
        when (val was = back) {
            is Back.Idle -> Unit
            is Back.Parked ->
                if (now.raw >= was.due.raw) {
                    val step = if (wait(was.step) < pauses.longestReturn) was.step + 1 else was.step
                    back = Back.Parked(step, now.after(spread.of(wait(step), now)), was.system, was.left)
                    home = Home(carrier.end, RouteLeads.Elsewhere)
                    return RouteOrder.CarryHome(Homeward.WayBack)
                }
            is Back.Returned -> if (now.raw >= was.until.raw) back = Back.Idle
        }
        val owed = hints
        if (owed !is Hints.Owed || now.raw < owed.at.raw) return RouteOrder.Nothing
        val order = asks(now)
        return if (answers is PathAnswers.InTime) RouteOrder.Nothing else order
    }

    private fun backAt(now: Nanos): Back {
        val away = carrier.seat == Seat.Beside && system.networkId != carrier.on
        return when (val was = back) {
            is Back.Idle -> if (away) parked(0, wait(0), now) else was
            is Back.Parked ->
                when {
                    carrier.seat == Seat.Platform -> {
                        val stop = if (now.since(was.left) <= pauses.shortStop) Stop.Short else Stop.Long
                        Back.Returned(was.step + 1, now, now.after(pauses.holdDown), system.networkId, stop)
                    }
                    !away -> Back.Idle
                    system != was.system -> parked(0, wait(0), now)
                    else -> was
                }
            is Back.Returned ->
                when {
                    !away -> was
                    system.networkId != was.on || (was.stop == Stop.Short && now.since(was.since) >= pauses.held) -> parked(0, wait(0), now)
                    else -> parked(was.resumeAt, doubled(was.resumeAt, pauses.longestFirstReturn), now)
                }
        }
    }

    private fun parked(
        step: Int,
        wait: Duration,
        now: Nanos,
    ) = Back.Parked(step, now.after(spread.of(wait, now)), system, now)

    private fun wait(step: Int): Duration = doubled(step, pauses.longestReturn)

    private fun doubled(
        step: Int,
        most: Duration,
    ): Duration {
        var wait = pauses.firstReturn
        repeat(step) { if (wait < most) wait *= 2 }
        return minOf(wait, most)
    }

    /** When it wants to hear of the time next. */
    fun wake(): RouteWake {
        val way =
            when (val now = back) {
                is Back.Idle -> RouteWake.Never
                is Back.Parked -> RouteWake.At(now.due)
                is Back.Returned -> RouteWake.At(now.until)
            }
        val owed = hints
        if (owed !is Hints.Owed) return way
        return if (way is RouteWake.At && way.time.raw <= owed.at.raw) way else RouteWake.At(owed.at)
    }

    /** Every route there is, the one that carries first. */
    fun routes(): List<RouteOnNetwork> {
        val to = asked
        val routes = arrayListOf(RouteOnNetwork(carrier.on, RoutePart.Carries(answers)))
        val way = back
        if (way is Back.Parked) {
            routes +=
                RouteOnNetwork(way.system.networkId, if (home.where == RouteLeads.Elsewhere) RoutePart.Tested else RoutePart.Left(way.due))
        }
        for (network in beside) {
            if (network == carrier.on) continue
            routes += RouteOnNetwork(network, if (to is Asked.Beside && to.network == network) RoutePart.Tested else RoutePart.Ready)
        }
        return routes
    }
}

private fun Nanos.since(earlier: Nanos): Duration = (raw - earlier.raw).nanoseconds
