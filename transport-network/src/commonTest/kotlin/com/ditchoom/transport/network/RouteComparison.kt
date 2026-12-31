@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.address.AroundVpn
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.network.networkId
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What is so of a connection from [at] on, and why its deciders are asked. */
internal class RouteFact(
    val at: Nanos,
    val sight: Sight,
    val what: Happened,
)

/** The first difference of a stretch: at [at], [one] and [other] were ordered, after [before] and ahead of [after]. */
internal class RouteDifference(
    val at: Nanos,
    val what: String,
    val before: List<String>,
    val after: List<String>,
) {
    override fun toString(): String =
        (before.map { "      $it" } + "  >>  ${at.seconds()} $what" + after.map { "      $it" }).joinToString("\n")
}

/** What [compare] saw of one connection. */
internal class Compared(
    val differences: List<RouteDifference>,
    /** How often the deciders were asked, and how often the first of them had something done. */
    val asked: Int,
    val orders: Map<String, Int>,
    /** Facts passed over between a difference and the next moment both could begin anew. */
    val passedOver: Int,
)

/** Makes a decider for a connection that carries as said, on a host whose network is as said. */
internal typealias MakesDecider = (CarryingEnd, NetworkState) -> RouteDecider

/**
 * Tells [one] and [other] the same [facts], and at each time either of them waits for that it came, and says where they do not order the same.
 *
 * What happened is given: neither decider's orders change it. After a difference the two know different things (one was told that its new end
 * was opened, one counts its pauses from later), so whatever differs next may only be the first difference again. Both are then made anew where
 * the connection is at rest: it answers in time on the network the platform names. There a new decider and an old one know the same but for how
 * the last returns went; that is lost, and only after a difference.
 */
internal fun compare(
    facts: List<RouteFact>,
    until: Nanos,
    one: MakesDecider,
    other: MakesDecider,
    /** Told of everything the first of them orders. */
    ordered: (Nanos, List<ToDo>) -> Unit = { _, _ -> },
): Compared {
    val differences = ArrayList<RouteDifference>()
    val orders = HashMap<String, Int>()
    var asked = 0
    var passedOver = 0
    var at = 0
    while (at < facts.size) {
        val first = facts[at]
        val pair = Pair(one(first.sight.carrier, first.sight.system), other(first.sight.carrier, first.sight.system))
        val said = ArrayDeque<String>()
        var different = false

        fun ask(
            now: Nanos,
            fact: RouteFact,
            what: Happened,
            next: Int,
        ) {
            asked++
            val a = pair.first.on(now, fact.sight, what)
            val b = pair.second.on(now, fact.sight, what)
            for (order in a) orders.merged(order.kind())
            if (a.isNotEmpty()) ordered(now, a)
            val radioA = pair.first.answersFor(fact.sight.answers)
            val radioB = pair.second.answersFor(fact.sight.answers)
            if (a != b || radioA != radioB) {
                different = true
                val how = if (a != b) "${a.line()} / ${b.line()}" else "for a radio $radioA / $radioB"
                val after = (next until minOf(next + AROUND, facts.size)).map { facts[it].line() }
                differences += RouteDifference(now, "${what.line()} ${fact.sight.line()}: $how", said.toList(), after)
            } else if (what !is Happened.Due || a.isNotEmpty()) {
                said += "${now.seconds()} ${what.line()} ${fact.sight.line()}${if (a.isEmpty()) "" else " -> ${a.line()}"}"
                if (said.size > AROUND) said.removeFirst()
            }
        }

        while (at < facts.size && !different) {
            val fact = facts[at]
            ask(fact.at, fact, fact.what, at + 1)
            val end = if (at + 1 < facts.size) facts[at + 1].at else until
            var turns = 0
            while (!different) {
                val due = earlier(pair.first.wake(), pair.second.wake())
                if (due !is RouteWake.At || due.time.raw > end.raw) break
                if (++turns > MOST_TURNS) throw AssertionError("a decider waits for a time that came: ${due.time.seconds()} ${fact.line()}")
                ask(Nanos(maxOf(due.time.raw, fact.at.raw)), fact, Happened.Due, at + 1)
            }
            at++
        }
        while (at < facts.size && !facts[at].sight.isAtRest()) {
            at++
            passedOver++
        }
    }
    return Compared(differences, asked, orders, passedOver)
}

private fun earlier(
    a: RouteWake,
    b: RouteWake,
): RouteWake =
    when {
        a !is RouteWake.At -> b
        b !is RouteWake.At -> a
        else -> if (a.time.raw <= b.time.raw) a else b
    }

/** Whether a decider made here knows what an older one does: the connection answers in time on the platform's network. */
private fun Sight.isAtRest(): Boolean = answers is PathAnswers.InTime && carrier.seat == Seat.Platform && system.networkId == carrier.on

private fun HashMap<String, Int>.merged(kind: String) {
    this[kind] = (this[kind] ?: 0) + 1
}

private fun ToDo.kind(): String =
    when (this) {
        is ToDo.GoBeside -> "GoBeside"
        is ToDo.GoHome -> "GoHome(${why.toString().substringAfterLast('.')})"
        else -> toString()
    }

private fun List<ToDo>.line(): String =
    if (isEmpty()) {
        "nothing"
    } else {
        joinToString(" + ") {
            if (it is ToDo.GoBeside) "GoBeside(${it.network.short()})" else it.kind()
        }
    }

private fun RouteFact.line(): String = "${at.seconds()} ${what.line()} ${sight.line()}"

private fun Happened.line(): String =
    when (this) {
        is Happened.Named -> "Named($route)"
        is Happened.Landed -> "Landed($route)"
        else -> toString()
    }

private fun Sight.line(): String {
    val named = if (system is NetworkState.Up) system.networkId.short() else "none"
    val seat = if (carrier.seat == Seat.Beside) " beside" else ""
    return "[on ${carrier.on.short()}$seat, ${answers.line()}, platform $named, could ${beside.map { it.short() }}]"
}

private fun PathAnswers.line(): String =
    when (this) {
        is PathAnswers.InTime -> "in time"
        is PathAnswers.Unsettled -> "not heard yet"
        is PathAnswers.Late -> "late"
        is PathAnswers.Silent -> "silent"
    }

/** The kind and nothing else: a network's number may be a real one. */
private fun NetworkId.short(): String =
    when (this) {
        is NetworkId.Link -> kind.short()
        is NetworkId.KindOnly -> kind.short()
        is NetworkId.Unidentified -> "?"
    }

private fun NetworkKind.short(): String =
    when (this) {
        is NetworkKind.Wifi -> "Wi-Fi"
        is NetworkKind.Cellular -> "mobile"
        is NetworkKind.Ethernet -> "cable"
        is NetworkKind.Vpn -> "VPN"
        is NetworkKind.Other -> "other"
    }

internal fun Nanos.seconds(): String = "+${raw / MILLI / THOUSAND}.${(raw / MILLI % THOUSAND).toString().padStart(3, '0')}"

private const val MILLI = 1_000_000L
private const val THOUSAND = 1_000L

/** How many lines are told before and after a difference. */
private const val AROUND = 6

/** Far more than the pauses of a day between two facts. */
private const val MOST_TURNS = 100_000

/** [RouteChoice] as QUIC runs it, or as a protocol that goes by an offer does. */
internal fun choiceOf(turn: Turn): MakesDecider = { first, system -> RouteChoiceDecider(first, system, turn) }

/** Deciders that are wrong in one thing each: what a comparison with [choiceOf] is there to find. */
internal fun wrongDeciders(turn: Turn): Map<String, MakesDecider> {
    val pauses =
        mapOf(
            "the first way back after 2 s" to pauses(firstReturn = 2),
            "the way back at least each 30 s" to pauses(longestReturn = 30),
            "a route that did not hold: 1 min at most" to pauses(longestFirstReturn = 60),
            "held down for 1 min" to pauses(holdDown = 60),
            "a short stop is 5 s" to pauses(shortStop = 5),
            "works again after 5 s" to pauses(held = 5),
            "questions 3 s apart" to pauses(hintsApart = 3),
        )
    return pauses.mapValues { (_, it) -> { first: CarryingEnd, system: NetworkState -> RouteChoiceDecider(first, system, turn, it) } } +
        Wrong.entries.filter { it != Wrong.Nothing }.associate {
            it.name to { first: CarryingEnd, system: NetworkState -> RouteChoiceDecider(first, system, turn, wrong = it) }
        } +
        mapOf(
            "the VPN choice is ignored" to { first, system -> RouteChoiceDecider(first, system, turn, around = AroundVpn.Allowed) },
            "into a VPN once it answers" to { first, system -> RouteChoiceDecider(first, system, turn, into = IntoVpn.OnceItAnswers) },
            "the next offer 1.5 s later" to
                { first, system -> RouteChoiceDecider(first, system, turn.with(Turn.ByOffer(1_500.milliseconds, 30.seconds))) },
            "offers 10 s apart at most" to
                { first, system -> RouteChoiceDecider(first, system, turn.with(Turn.ByOffer(1.seconds, 10.seconds))) },
        )
}

private fun Turn.with(offers: Turn.ByOffer): Turn =
    when (this) {
        is Turn.OnMyOwn -> this
        is Turn.ByOffer -> offers
    }

private fun pauses(
    firstReturn: Int = 1,
    longestReturn: Int = 60,
    longestFirstReturn: Int = 300,
    holdDown: Int = 600,
    shortStop: Int = 15,
    held: Int = 15,
    hintsApart: Int = 2,
) = RoutePauses(
    firstReturn.seconds,
    longestReturn.seconds,
    longestFirstReturn.seconds,
    holdDown.seconds,
    shortStop.seconds,
    held.seconds,
    hintsApart.seconds,
)
