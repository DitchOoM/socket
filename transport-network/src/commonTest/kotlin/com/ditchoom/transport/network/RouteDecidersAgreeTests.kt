@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.network.networkId
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Two deciders of routes over generated days of a connection: networks, a VPN, stops, late answers, hints and time in orders drawn from a seed. The first one's
 * orders are carried out, or not, and both are told what came of it, so the story goes on as a connection's does. It ends with the first difference.
 *
 * It is the ground of [RouteChoiceOrdersTests] with the events coming again and again, which is what the pauses and the memory of returns need,
 * and with what no recording of a phone has: a VPN.
 */
class RouteDecidersAgreeTests {
    private class Told(
        val difference: String,
        val orders: Set<String>,
        val steps: Int,
    )

    private sealed interface Going {
        data object Nowhere : Going

        data object Home : Going

        data object NewEnd : Going

        class Beside(
            val network: NetworkId,
        ) : Going
    }

    private class Story(
        seed: Int,
        private val turn: Turn,
        one: MakesDecider,
        other: MakesDecider,
    ) {
        private val random = Random(seed)
        private var now = 0L
        private var system: NetworkState = up(WIFI)
        private var beside = emptyList<NetworkId>()
        private var carrier = CarryingEnd(0, WIFI, Seat.Platform)
        private var answers: PathAnswers = PathAnswers.InTime
        private var stops = 0L
        private var going: Going = Going.Nowhere
        private val first = one(carrier, system)
        private val second = other(carrier, system)
        private val orders = HashSet<String>()
        private var difference = ""

        fun tell(): Told {
            var steps = 0
            while (steps < STEPS && difference.isEmpty()) {
                steps++
                passes(PAUSES.random(random))
                if (difference.isEmpty()) happens()
            }
            return Told(difference, orders, steps)
        }

        private fun passes(pause: Long) {
            val until = now + pause
            while (difference.isEmpty()) {
                val next = listOf(first.wake(), second.wake()).filterIsInstance<RouteWake.At>().minOfOrNull { it.time.raw } ?: break
                if (next > until) break
                now = maxOf(now, next)
                asks(Happened.Due)
            }
            now = until
        }

        private fun happens() {
            when (random.nextInt(25)) {
                0, 1, 2 -> stops(silent = true)
                3, 4 -> stops(silent = false)
                5, 6, 7 -> answers()
                8, 9 -> {
                    beside = if (beside.isEmpty()) listOf(if (carrier.on == MOBILE) WIFI else MOBILE) else emptyList()
                    asks(Happened.Looked)
                }
                10, 11 -> names(up(WIFI))
                12 -> names(up(MOBILE))
                13 -> names(up(VPN))
                14 -> names(NetworkState.Offline)
                15 -> names(NetworkState.Routable(WIFI, InternetAccess.Observed.Pending))
                16 -> asks(Happened.Said)
                17 -> asks(Happened.GivenBack)
                18 -> if (turn is Turn.ByOffer) asks(Happened.Untold)
                24 -> if (turn is Turn.ByOffer) asks(Happened.Offered)
                19 -> if (system is NetworkState.Up) asks(Happened.Named(Route.SameAddressElsewhere))
                else -> arrives()
            }
        }

        private fun stops(silent: Boolean) {
            if (answers is PathAnswers.Silent) return
            if (answers !is PathAnswers.Late) stops++
            answers = if (silent) PathAnswers.Silent(stops) else PathAnswers.Late(stops)
            asks(Happened.Looked)
        }

        private fun answers() {
            if (answers is PathAnswers.InTime) return
            answers = PathAnswers.InTime
            asks(Happened.Looked)
        }

        private fun names(state: NetworkState) {
            system = state
            asks(Happened.Named(route()))
        }

        private fun route(): Route =
            when {
                system !is NetworkState.Up -> Route.None
                system.networkId == carrier.on -> Route.Here
                else -> Route.Elsewhere
            }

        private fun arrives() {
            val to = going
            going = Going.Nowhere
            carrier =
                when (to) {
                    is Going.Nowhere -> return
                    is Going.NewEnd -> CarryingEnd(carrier.end + 1, carrier.on, carrier.seat)
                    is Going.Home ->
                        if (system is NetworkState.Up) {
                            CarryingEnd(
                                carrier.end + 1,
                                system.networkId,
                                Seat.Platform,
                            )
                        } else {
                            return
                        }
                    is Going.Beside -> CarryingEnd(carrier.end + 1, to.network, Seat.Beside)
                }
            answers = if (random.nextBoolean()) PathAnswers.InTime else PathAnswers.Unsettled(stops)
            asks(Happened.Landed(route()))
        }

        private fun asks(what: Happened) {
            val sight = Sight(carrier, answers, system, beside, if (system is NetworkState.Up) NewEnd.Possible else NewEnd.Impossible)
            val a = first.on(Nanos(now), sight, what)
            val b = second.on(Nanos(now), sight, what)
            val radio = Pair(first.answersFor(answers), second.answersFor(answers))
            if (a != b || radio.first != radio.second) {
                difference = "${Nanos(now).seconds()} $what: $a / $b, for a radio $radio"
                return
            }
            for (order in a) {
                orders += order.toString()
                going =
                    when (order) {
                        is ToDo.GoBeside -> Going.Beside(order.network)
                        is ToDo.GoHome -> Going.Home
                        is ToDo.OpenNewEnd -> if (system is NetworkState.Up) Going.NewEnd else going
                        is ToDo.Stay, is ToDo.Drop -> Going.Nowhere
                        is ToDo.Tell, is ToDo.Ask -> going
                    }
            }
        }
    }

    private fun stories(
        turn: Turn,
        other: MakesDecider,
        each: (Told) -> Unit,
    ) {
        repeat(STORIES) { seed -> each(Story(seed, turn, choiceOf(turn), other).tell()) }
    }

    @Test
    fun theDeciderOfTodayAgreesWithItself() {
        for (turn in listOf(Turn.OnMyOwn, BY_OFFER)) {
            val orders = HashSet<String>()
            var steps = 0
            stories(turn, choiceOf(turn)) { told ->
                assertEquals("", told.difference)
                orders += told.orders
                steps += told.steps
            }
            println("[deciders] $STORIES stories, $steps events, ordered ${orders.sorted()}")
            val kinds = orders.map { it.substringBefore('(') }.toSet()
            val offers = if (turn is Turn.ByOffer) setOf("Tell") else setOf("Stay")
            assertEquals(setOf("GoBeside", "GoHome", "OpenNewEnd", "Drop", "Ask") + offers, kinds)
            for (why in listOf(Homeward.Named, Homeward.WayBack, Homeward.IntoVpn, Homeward.IntoBetterVpn)) {
                assertTrue(ToDo.GoHome(why).toString() in orders, "$why is never ordered")
            }
        }
    }

    @Test
    fun aDeciderThatIsWrongInOneThingIsFound() {
        for (turn in listOf(Turn.OnMyOwn, BY_OFFER)) {
            val unseen = ArrayList<String>()
            for ((name, wrong) in wrongDeciders(turn)) {
                // The first story that shows it is enough: only what no story shows is told all of them.
                val shows = { seed: Int -> Story(seed, turn, choiceOf(turn), wrong).tell().difference.isNotEmpty() }
                val first = (0 until STORIES).firstOrNull(shows)
                println("[deciders] $name: ${if (first == null) "in none of $STORIES stories" else "first in story $first"}")
                if (first == null) unseen += name
            }
            val others = if (turn is Turn.OnMyOwn) OF_OFFERS else NEVER_BY_OFFER
            assertEquals(others, unseen.toSet())
        }
    }

    private companion object {
        const val STORIES = 1_000
        const val STEPS = 250
        const val MILLI = 1_000_000L
        val PAUSES = listOf(0L, 1L, 100L, 700L, 1_500L, 2_500L, 4_000L, 7_000L, 9_000L, 20_000L, 70_000L, 400_000L).map { it * MILLI }
        val WIFI = NetworkId.Link(NetworkKind.Wifi, 1L)
        val MOBILE = NetworkId.Link(NetworkKind.Cellular, 2L)
        val VPN = NetworkId.Link(NetworkKind.Vpn(emptySet()), 3L)

        /** A protocol that goes by itself makes no offers. */
        val OF_OFFERS = setOf("the next offer 1.5 s later", "offers 10 s apart at most")

        /** Where the route leads for an end that landed matters only to a move that may be taken back, and an offer is not. */
        val NEVER_BY_OFFER = setOf(Wrong.LandingLost.name)

        fun up(network: NetworkId): NetworkState = NetworkState.Routable(network, InternetAccess.Observed.Confirmed)
    }
}
