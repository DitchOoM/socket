@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.address.AroundVpn
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.network.networkId
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.testkit.orders.Effort
import com.ditchoom.sansio.testkit.orders.World
import com.ditchoom.sansio.testkit.orders.everyOrder
import kotlin.test.Test

/**
 * The route machine beside a small protocol that does what it is ordered, in the orders in which two networks, a VPN, the platform's words
 * and the time can come. Once for a protocol that goes by itself, once for one that offers to its peer.
 */
class RouteChoiceOrdersTests {
    /** What a protocol was sent to and has not reached. */
    private sealed interface Going {
        data object Nowhere : Going

        data object Home : Going

        class Beside(
            val network: NetworkId,
        ) : Going
    }

    private class Protocol(
        private val turn: Turn,
    ) {
        var now = 0L
        var system: NetworkState = up(WIFI)
        var beside: List<NetworkId> = emptyList()
        var carrier = CarryingEnd(0, WIFI, Seat.Platform)
        var answers: PathAnswers = PathAnswers.InTime
        var going: Going = Going.Nowhere
        var newEnds = 0
        private var stops = 0L
        val choice = RouteChoice(TEST_PAUSES, turn, { pause, _ -> pause }, AroundVpn.Never, carrier, system)

        fun stops(silent: Boolean) {
            if (answers !is PathAnswers.Stopped) stops++
            answers = if (silent) PathAnswers.Silent(stops) else PathAnswers.Late(stops)
        }

        /** The platform's route is on [network] now, or was looked at again. */
        fun names(network: NetworkId) {
            system = up(network)
            happens(RouteEvent.Hint)
            does(choice.on(Nanos(now), RouteEvent.Found(carrier.end, if (carrier.on == network) RouteLeads.Here else RouteLeads.Elsewhere)))
            happens()
        }

        fun arrives() {
            val to = going
            going = Going.Nowhere
            carrier =
                when (to) {
                    is Going.Nowhere -> return
                    is Going.Home -> CarryingEnd(carrier.end + 1, system.networkId, Seat.Platform)
                    is Going.Beside -> CarryingEnd(carrier.end + 1, to.network, Seat.Beside)
                }
            answers = PathAnswers.InTime
            happens()
        }

        fun waits() {
            val wake = choice.wake()
            if (wake is RouteWake.At) now = maxOf(now, wake.time.raw)
            happens(RouteEvent.Time)
        }

        fun happens(event: RouteEvent? = null) {
            looks()
            if (event != null) {
                var turns = 0
                while (true) {
                    val order = choice.on(Nanos(now), event)
                    does(order)
                    if (order is RouteOrder.Nothing || event !is RouteEvent.Time) break
                    if (++turns > 4) throw AssertionError("the time that came is never used up")
                }
            }
            does(choice.next())
        }

        private fun looks() {
            choice.on(Nanos(now), RouteEvent.Look(carrier, answers, system))
            does(choice.on(Nanos(now), RouteEvent.Beside(beside)))
        }

        fun does(order: RouteOrder) {
            when (order) {
                is RouteOrder.Nothing, is RouteOrder.Ask, is RouteOrder.Tell -> Unit
                is RouteOrder.CarryBeside -> {
                    if (order.network !in beside) throw AssertionError("sent to $order, which is not there")
                    if (carrier.seat == Seat.Beside) throw AssertionError("sent beside from beside")
                    if (defaultRouteOf(system) !is DefaultRoute.Bare) throw AssertionError("sent around a VPN")
                    going = Going.Beside(order.network)
                }
                is RouteOrder.CarryHome -> if (system is NetworkState.Up) going = Going.Home
                is RouteOrder.Renew -> {
                    newEnds++
                    choice.on(Nanos(now), RouteEvent.Renewed(order.stop))
                }
                is RouteOrder.Stay -> {
                    if (turn is Turn.ByOffer) throw AssertionError("an offer that went out was taken back")
                    going = Going.Nowhere
                }
                is RouteOrder.Drop -> if (going is Going.Beside) going = Going.Nowhere
            }
        }
    }

    private fun world(turn: Turn): World.() -> Unit =
        {
            val it = Protocol(turn)
            may("the route is silent") {
                it.stops(silent = true)
                it.happens()
            }
            may("it is silent again", whenever = { it.answers !is PathAnswers.Silent }) {
                it.stops(silent = true)
                it.happens()
            }
            may("an answer is late", whenever = { it.answers !is PathAnswers.Silent }) {
                it.stops(silent = false)
                it.happens()
            }
            may("the route answers") {
                it.answers = PathAnswers.InTime
                it.happens()
            }
            may("mobile is there") {
                it.beside = listOf(MOBILE)
                it.happens()
            }
            may("mobile is gone", whenever = { it.beside.isNotEmpty() }) {
                it.beside = emptyList()
                if (it.carrier.seat == Seat.Beside) it.stops(silent = true)
                it.happens()
            }
            may("the platform names mobile") { it.names(MOBILE) }
            may("the platform names Wi-Fi") { it.names(WIFI) }
            may("a VPN starts") { it.names(VPN) }
            may("the protocol gets there", whenever = { it.going !is Going.Nowhere }) { it.arrives() }
            may("there is an end to tell of") { it.does(it.choice.on(Nanos(it.now), RouteEvent.Untold(ToTell.AnEnd))) }
            may("time passes") { it.waits() }

            always("a silent route is left for a network that is there") {
                it.answers !is PathAnswers.Silent ||
                    it.carrier.seat == Seat.Beside ||
                    it.beside.isEmpty() ||
                    it.system == up(VPN) ||
                    it.going !is Going.Nowhere
            }
            always("a silent route with nothing beside it is given a new end") {
                it.answers !is PathAnswers.Silent || it.beside.isNotEmpty() || it.newEnds > 0
            }
            always("the way back from a network beside has its time") {
                it.carrier.seat == Seat.Platform || it.system.networkId == it.carrier.on || it.choice.wake() is RouteWake.At
            }
            always("one route carries, and is told first") {
                val routes = it.choice.routes()
                routes.count { route -> route.part is RoutePart.Carries } == 1 && routes.first().network == it.carrier.on
            }
        }

    @Test
    fun aProtocolThatGoesByItselfHasAWayOutOfEveryState() {
        println(everyOrder(EFFORT, world(Turn.OnMyOwn)))
    }

    @Test
    fun aProtocolThatOffersIsNeverAskedToTakeItBack() {
        println(everyOrder(EFFORT, world(BY_OFFER)))
    }

    private companion object {
        val EFFORT = Effort.Default.withRuns(1_500).withSamples(300)
        val WIFI = NetworkId.Link(NetworkKind.Wifi, 1L)
        val MOBILE = NetworkId.Link(NetworkKind.Cellular, 2L)
        val VPN = NetworkId.Link(NetworkKind.Vpn(emptySet()), 3L)

        fun up(network: NetworkId): NetworkState = NetworkState.Routable(network, InternetAccess.Observed.Confirmed)
    }
}
