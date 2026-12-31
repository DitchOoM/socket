@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.network.networkId
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Sequences of the kinds phones met, written by hand with round times: what came, and what today's decider orders for it. Whatever takes its place
 * orders the same.
 */
class RouteSequencesTests {
    /** Writes the facts of one connection, which begins on a Wi-Fi that works, with mobile there beside it. */
    private class Sequence {
        val facts = ArrayList<RouteFact>()
        private var at = 0L
        private var system: NetworkState = up(WIFI)
        private var carrier = CarryingEnd(0, WIFI, Seat.Platform)
        private var answers: PathAnswers = PathAnswers.InTime
        private var stops = 0L
        private var beside: List<NetworkId> = listOf(MOBILE)

        init {
            says(Happened.Looked)
        }

        /** [seconds] from the start on, what follows. */
        fun at(seconds: Double) {
            at = (seconds * 1e9).toLong()
        }

        fun late() = stopped { PathAnswers.Late(it) }

        fun silent() = stopped { PathAnswers.Silent(it) }

        private fun stopped(how: (Long) -> PathAnswers) {
            if (answers !is PathAnswers.Late) stops++
            answers = how(stops)
            says(Happened.Looked)
        }

        fun answers() {
            answers = PathAnswers.InTime
            says(Happened.Looked)
        }

        /** The platform names [state], and nothing else is there but what is [beside] it. */
        fun names(
            state: NetworkState,
            beside: List<NetworkId> = emptyList(),
        ) {
            system = state
            this.beside = beside
            says(Happened.Named(route()))
        }

        fun saysAgain() = says(Happened.Said)

        fun landsOn(
            network: NetworkId,
            seat: Seat,
        ) {
            carrier = CarryingEnd(carrier.end + 1, network, seat)
            answers = PathAnswers.InTime
            says(Happened.Landed(route()))
        }

        private fun route(): Route =
            when {
                system !is NetworkState.Up -> Route.None
                system.networkId == carrier.on -> Route.Here
                else -> Route.Elsewhere
            }

        private fun says(what: Happened) {
            facts +=
                RouteFact(
                    Nanos(at),
                    Sight(
                        carrier,
                        answers,
                        system,
                        beside,
                        if (route() ==
                            Route.None
                        ) {
                            NewEnd.Impossible
                        } else {
                            NewEnd.Possible
                        },
                    ),
                    what,
                )
        }
    }

    private fun ordered(
        until: Int,
        write: Sequence.() -> Unit,
    ): List<String> {
        val orders = ArrayList<String>()
        val facts = Sequence().apply(write).facts
        val same =
            compare(facts, Nanos(until * SECOND), choiceOf(Turn.OnMyOwn), choiceOf(Turn.OnMyOwn)) { at, todo ->
                orders += "${at.seconds()} ${todo.joinToString { it.named() }}"
            }
        assertEquals(0, same.differences.size)
        return orders
    }

    private fun ToDo.named(): String =
        when (this) {
            is ToDo.GoBeside -> if (network == MOBILE) "beside, on mobile" else "beside, on Wi-Fi"
            is ToDo.GoHome -> "home"
            is ToDo.OpenNewEnd -> "a new end"
            is ToDo.Ask -> "ask"
            is ToDo.Stay -> "stay"
            is ToDo.Drop -> "drop"
            is ToDo.Tell -> "tell"
        }

    /** A Wi-Fi at its edge: it stops, mobile carries, it is back soon, and stops again. Between two stops an answer is only late: waited out. */
    @Test
    fun aWifiThatStopsAgainAndAgainIsTriedEverLater() {
        val orders =
            ordered(until = 60) {
                fun stopsAt(
                    stop: Double,
                    back: Double,
                ) {
                    at(stop)
                    silent()
                    at(stop + 0.2)
                    landsOn(MOBILE, Seat.Beside)
                    at(back)
                    landsOn(WIFI, Seat.Platform)
                }
                stopsAt(10.0, back = 11.4)
                stopsAt(20.0, back = 24.4)
                at(30.0)
                late()
                at(30.3)
                answers()
                stopsAt(32.0, back = 48.4)
            }
        assertEquals(
            listOf(
                "+10.000 beside, on mobile",
                "+11.200 home",
                "+20.000 beside, on mobile",
                "+24.200 home",
                "+32.000 beside, on mobile",
                "+48.200 home",
            ),
            orders,
        )
    }

    /** Out of the door: the Wi-Fi stops, there is no network for a moment, then the platform names mobile. */
    @Test
    fun wifiGoneThenNoNetworkThenMobile() {
        val orders =
            ordered(until = 30) {
                at(10.0)
                late()
                at(11.5)
                silent()
                at(12.0)
                names(NetworkState.Offline)
                at(12.2)
                names(up(MOBILE))
                at(12.4)
                landsOn(MOBILE, Seat.Platform)
            }
        assertEquals(
            listOf(
                "+10.000 beside, on mobile",
                "+11.500 beside, on mobile",
                "+12.000 drop, a new end",
                "+12.200 home, a new end",
            ),
            orders,
        )
    }

    /** Coming home: mobile works, the platform names a Wi-Fi that is not usable yet, then says that it is. */
    @Test
    fun mobileThenAWifiThatIsConfirmedLater() {
        val orders =
            ordered(until = 30) {
                at(1.0)
                names(up(MOBILE))
                at(1.2)
                landsOn(MOBILE, Seat.Platform)
                at(10.0)
                names(NetworkState.Routable(WIFI, InternetAccess.Observed.Pending), listOf(MOBILE))
                at(10.5)
                names(up(WIFI), listOf(MOBILE))
                at(11.0)
                landsOn(WIFI, Seat.Platform)
            }
        assertEquals(
            listOf(
                "+1.000 home",
                "+10.000 home",
                "+10.500 home",
            ),
            orders,
        )
    }

    /** Bad mobile in the open: silent with nothing beside it, while the platform goes on to speak. */
    @Test
    fun aSilentMobileWithNothingBesideIt() {
        val orders =
            ordered(until = 60) {
                at(1.0)
                names(up(MOBILE))
                at(1.2)
                landsOn(MOBILE, Seat.Platform)
                at(10.0)
                silent()
                for (word in listOf(10.5, 11.0, 13.0, 13.1)) {
                    at(word)
                    saysAgain()
                }
                at(20.0)
                answers()
                at(21.0)
                saysAgain()
            }
        assertEquals(
            listOf(
                "+1.000 home",
                "+10.000 a new end",
                "+10.500 ask",
                "+12.500 ask",
                "+14.500 ask",
            ),
            orders,
        )
    }

    private companion object {
        const val SECOND = 1_000_000_000L
        val WIFI = NetworkId.Link(NetworkKind.Wifi, 1L)
        val MOBILE = NetworkId.Link(NetworkKind.Cellular, 2L)

        fun up(network: NetworkId): NetworkState = NetworkState.Routable(network, InternetAccess.Observed.Confirmed)
    }
}
