@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.address.AroundVpn
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkState
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos

/**
 * Whatever decides when a connection goes to another network, as [compare] and the generated orders see it: [RouteChoice] today, and the form
 * that may take its place. Two of them are told the same, and must order the same at the same moments.
 */
internal interface RouteDecider {
    /** [what] happened at [now], while the connection is as [sight] shows it: everything that is to be done for it, in order. */
    fun on(
        now: Nanos,
        sight: Sight,
        what: Happened,
    ): List<ToDo>

    /** When it wants to hear of the time next. */
    fun wake(): RouteWake

    /** How the route answers, for whoever asks for another radio because of it. */
    fun answersFor(answers: PathAnswers): PathAnswers
}

/** The connection and its host at one moment. */
internal class Sight(
    val carrier: CarryingEnd,
    val answers: PathAnswers,
    val system: NetworkState,
    /** Networks beside the platform's that could carry now, the best first. */
    val beside: List<NetworkId>,
    val newEnd: NewEnd,
)

/** Whether a new end on the platform's route can be opened now: not without a network, nor without a route. */
internal enum class NewEnd { Possible, Impossible }

/** Why a decider is asked. */
internal sealed interface Happened {
    /** The path answers otherwise than before, or what is beside changed. */
    data object Looked : Happened

    /** The platform named its network, or its addresses, and the route was asked for. */
    data class Named(
        val route: Route,
    ) : Happened

    /** Another end carries; the platform's route was not asked for since. */
    data class Landed(
        val route: Route,
    ) : Happened

    /** The platform spoke, and what it says is as before. */
    data object Said : Happened

    /** Networks beside the platform's are not asked for any more. */
    data object GivenBack : Happened

    /** There is an end of ours the peer was not told of. */
    data object Untold : Happened

    /** The protocol made an offer for a reason of its own. */
    data object Offered : Happened

    /** A time came that one of the deciders waited for. */
    data object Due : Happened
}

/** What asking for the platform's route said. */
internal enum class Route {
    Here,
    Elsewhere,

    /** The address that carries is on another network now: the connection's socket is opened again there. */
    SameAddressElsewhere,
    None,
}

/** One thing that is to be done. */
internal sealed interface ToDo {
    data class GoBeside(
        val network: NetworkId,
    ) : ToDo

    data class GoHome(
        val why: Homeward,
    ) : ToDo

    data object OpenNewEnd : ToDo

    data object Tell : ToDo

    data object Stay : ToDo

    data object Drop : ToDo

    data object Ask : ToDo
}

/** How a protocol calls a decider that is a [RouteChoice]; a [Wrong] one makes one mistake. */
internal class RouteChoiceDecider(
    first: CarryingEnd,
    system: NetworkState,
    turn: Turn = Turn.OnMyOwn,
    pauses: RoutePauses = TEST_PAUSES,
    around: AroundVpn = AroundVpn.Never,
    into: IntoVpn = IntoVpn.WhenBetter,
    spread: Spread = Spread { pause, _ -> pause },
    private val wrong: Wrong = Wrong.Nothing,
) : RouteDecider {
    private val choice = RouteChoice(pauses, turn, spread, around, first, system, into)
    private var hints = 0

    /** As QUIC's network feed calls it: a look first, then what happened, then what the platform's word asks, then what a stop asks. */
    override fun on(
        now: Nanos,
        sight: Sight,
        what: Happened,
    ): List<ToDo> {
        val todo = ArrayList<ToDo>()
        if (wrong == Wrong.HintBeforeTheLook && what is Happened.Named) todo += choice.on(now, RouteEvent.Hint)
        look(now, sight)
        when (what) {
            is Happened.Looked -> Unit
            is Happened.Named -> named(now, sight, what.route, todo)
            is Happened.Landed ->
                if (choice.isUnjudged && what.route != Route.None && wrong != Wrong.LandingLost) {
                    choice.on(now, RouteEvent.Arrived(sight.carrier.end, what.route.leads())).nothing()
                }
            is Happened.Said -> hinted(now, todo)
            is Happened.GivenBack -> if (wrong != Wrong.GivenBackLost) choice.on(now, RouteEvent.BesideGivenBack).nothing()
            is Happened.Untold -> todo += choice.on(now, RouteEvent.Untold(ToTell.AnEnd))
            is Happened.Offered -> choice.on(now, RouteEvent.Offered).nothing()
            is Happened.Due -> passed(now, todo)
        }
        look(now, sight)
        if (wrong == Wrong.StopBeforeBeside) stopped(now, sight, todo)
        if (wrong != Wrong.BesideLost) todo += choice.on(now, RouteEvent.Beside(sight.beside))
        if (wrong != Wrong.StopBeforeBeside) stopped(now, sight, todo)
        return todo
    }

    private fun look(
        now: Nanos,
        sight: Sight,
    ) {
        val answers = sight.answers
        val told = if (wrong == Wrong.LateIsSilent && answers is PathAnswers.Late) PathAnswers.Silent(answers.stop) else answers
        choice.on(now, RouteEvent.Look(sight.carrier, told, sight.system)).nothing()
    }

    private fun named(
        now: Nanos,
        sight: Sight,
        route: Route,
        todo: ArrayList<ToDo>,
    ) {
        if (route != Route.None && wrong != Wrong.RouteLost) {
            todo += choice.on(now, RouteEvent.Found(sight.carrier.end, route.leads()))
            if (route == Route.SameAddressElsewhere && wrong != Wrong.ReplacedLost) {
                choice.on(now, RouteEvent.Replaced(sight.answers.stops())).nothing()
            }
        }
        if (route == Route.Here && wrong != Wrong.HintBeforeTheLook) hinted(now, todo)
    }

    private fun hinted(
        now: Nanos,
        todo: ArrayList<ToDo>,
    ) {
        hints++
        if (wrong == Wrong.EveryHintLost || (wrong == Wrong.EverySecondHintLost && hints % 2 == 0)) return
        todo += choice.on(now, RouteEvent.Hint)
    }

    private fun passed(
        now: Nanos,
        todo: ArrayList<ToDo>,
    ) {
        repeat(MOST_AT_ONCE) {
            val order = choice.on(now, RouteEvent.Time)
            if (order is RouteOrder.Nothing) return
            todo += order
        }
        throw AssertionError("the time that came is never used up")
    }

    private fun stopped(
        now: Nanos,
        sight: Sight,
        todo: ArrayList<ToDo>,
    ) {
        val order = choice.next()
        todo += order
        if (order is RouteOrder.Renew && sight.newEnd == NewEnd.Possible && wrong != Wrong.RenewedLost) {
            choice.on(now, RouteEvent.Renewed(order.stop)).nothing()
        }
    }

    override fun wake(): RouteWake = choice.wake()

    override fun answersFor(answers: PathAnswers): PathAnswers = choice.answersFor(answers)

    private operator fun ArrayList<ToDo>.plusAssign(order: RouteOrder) {
        when (order) {
            is RouteOrder.Nothing -> Unit
            is RouteOrder.CarryBeside -> add(ToDo.GoBeside(order.network))
            is RouteOrder.CarryHome -> add(ToDo.GoHome(order.why))
            is RouteOrder.Renew -> add(ToDo.OpenNewEnd)
            is RouteOrder.Tell -> add(ToDo.Tell)
            is RouteOrder.Stay -> add(ToDo.Stay)
            is RouteOrder.Drop -> add(ToDo.Drop)
            is RouteOrder.Ask -> add(ToDo.Ask)
        }
    }

    /** What is told here orders nothing by the machine's own words; it is a fault of the comparison if it does. */
    private fun RouteOrder.nothing() {
        if (this !is RouteOrder.Nothing) throw AssertionError("ordered $this for what orders nothing")
    }

    private companion object {
        const val MOST_AT_ONCE = 5
    }
}

internal fun PathAnswers.stops(): Long =
    when (this) {
        is PathAnswers.InTime -> 0L
        is PathAnswers.Stopped -> stop
    }

private fun Route.leads(): RouteLeads = if (this == Route.Here) RouteLeads.Here else RouteLeads.Elsewhere

/** One mistake in how a decider is told or tells: what a comparison is to find. */
internal enum class Wrong {
    Nothing,

    /** Two events change places. */
    StopBeforeBeside,
    HintBeforeTheLook,

    EveryHintLost,
    EverySecondHintLost,
    RouteLost,
    LandingLost,
    ReplacedLost,
    GivenBackLost,
    BesideLost,
    RenewedLost,
    LateIsSilent,
}
