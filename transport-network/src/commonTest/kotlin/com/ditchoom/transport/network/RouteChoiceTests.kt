@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.address.AroundVpn
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.TransportConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** What an app's networks do, and what a connection is ordered: events and times only. */
class RouteChoiceTests {
    private var clock = 0L
    private var end = 0L
    private var stops = 0L

    private fun choice(
        turn: Turn = Turn.OnMyOwn,
        spread: Spread = Spread { pause, _ -> pause },
        around: AroundVpn = AroundVpn.Never,
        into: IntoVpn = IntoVpn.WhenBetter,
    ) = RouteChoice(TEST_PAUSES, turn, spread, around, CarryingEnd(0, WIFI, Seat.Platform), up(WIFI), into)

    private fun RouteChoice.on(event: RouteEvent) = on(Nanos(clock), event)

    private fun RouteChoice.carries(
        on: NetworkId,
        seat: Seat,
        answers: PathAnswers = PathAnswers.InTime,
        system: NetworkState = up(WIFI),
    ) = on(RouteEvent.Look(CarryingEnd(end, on, seat), answers, system))

    private fun RouteChoice.goesBeside() {
        end++
        carries(MOBILE, Seat.Beside)
    }

    private fun RouteChoice.comesHome() {
        end++
        carries(WIFI, Seat.Platform)
    }

    private fun RouteChoice.wakeSeconds(): Long = (assertIs<RouteWake.At>(wake()).time.raw - clock) / SECOND

    private fun RouteChoice.wakes(): RouteOrder {
        clock = assertIs<RouteWake.At>(wake()).time.raw
        return on(RouteEvent.Time)
    }

    @Test
    fun aSilentRouteIsLeftForANetworkBesideItOnceAndForNoneItIsGivenANewEnd() {
        val choice = choice()
        choice.carries(WIFI, Seat.Platform, PathAnswers.Late(1))
        assertEquals(RouteOrder.Nothing, choice.next(), "a late answer is no reason for a new end")
        choice.carries(WIFI, Seat.Platform, PathAnswers.Silent(1))
        assertEquals(RouteOrder.Renew(1), choice.next())
        assertEquals(RouteOrder.Renew(1), choice.next(), "asked until it was done")
        choice.on(RouteEvent.Renewed(1))
        assertEquals(RouteOrder.Nothing, choice.next())
        choice.on(RouteEvent.Beside(listOf(MOBILE)))
        assertEquals(RouteOrder.CarryBeside(MOBILE), choice.next())
        assertEquals(RouteOrder.Nothing, choice.next(), "asked twice for one stop")
    }

    /** Sent there for a late answer, a connection is sent again once the route is silent: the first may have been turned down. */
    @Test
    fun aLateAnswerAndTheSilenceAfterItAreAskedForEach() {
        val choice = choice()
        choice.on(RouteEvent.Beside(listOf(MOBILE)))
        choice.carries(WIFI, Seat.Platform, PathAnswers.Late(1))
        assertEquals(RouteOrder.CarryBeside(MOBILE), choice.next())
        choice.carries(WIFI, Seat.Platform, PathAnswers.Silent(1))
        assertEquals(RouteOrder.CarryBeside(MOBILE), choice.next())
        assertEquals(RouteOrder.Drop, choice.on(RouteEvent.Beside(emptyList())))
        assertEquals(RouteOrder.Renew(1), choice.next(), "the network it was sent to is gone")
    }

    /** Several networks beside: the best one there is, and the next best once it is gone. */
    @Test
    fun theBestNetworkBesideIsTakenFirst() {
        val choice = choice()
        choice.on(RouteEvent.Beside(listOf(MOBILE, OTHER)))
        choice.carries(WIFI, Seat.Platform, PathAnswers.Silent(1))
        assertEquals(RouteOrder.CarryBeside(MOBILE), choice.next())
        assertEquals(RouteOrder.Drop, choice.on(RouteEvent.Beside(listOf(OTHER))))
        assertEquals(RouteOrder.CarryBeside(OTHER), choice.next())
        assertEquals(listOf(WIFI, OTHER), choice.routes().map { it.network })
        assertEquals(RoutePart.Tested, choice.routes().last().part)
    }

    /** A VPN beside a way that answers takes the connection only if it is better, and one beside a way that stopped once it answers; it is asked on the schedule. */
    @Test
    fun aVpnIsGoneToWhenItIsBetterOrWhatCarriesStopped() {
        for (turn in listOf(Turn.OnMyOwn, BY_OFFER)) {
            val choice = choice(turn)
            choice.carries(WIFI, Seat.Platform, system = up(VPN))
            assertEquals(RouteOrder.CarryHome(Homeward.IntoBetterVpn), choice.on(RouteEvent.Found(0, RouteLeads.Elsewhere)))
            choice.carries(WIFI, Seat.Platform, PathAnswers.Late(1), up(VPN))
            assertEquals(Homeward.IntoVpn, choice.homeward)
            choice.carries(MOBILE, Seat.Beside, system = up(VPN))
            assertEquals(Homeward.IntoBetterVpn, choice.homeward)
        }
        val choice = choice()
        choice.carries(WIFI, Seat.Platform, system = up(VPN))
        choice.on(RouteEvent.Found(0, RouteLeads.Elsewhere)).let { }
        choice.carries(WIFI, Seat.Platform, system = up(VPN))
        assertEquals(RouteOrder.CarryHome(Homeward.IntoBetterVpn), choice.wakes())
        choice.carries(VPN, Seat.Platform, system = up(VPN))
        assertEquals(Homeward.Named, choice.homeward, "it is in there")
    }

    @Test
    fun withTheAppsWordAVpnIsGoneToOnceItAnswers() {
        val choice = choice(into = IntoVpn.OnceItAnswers)
        choice.carries(WIFI, Seat.Platform, system = up(VPN))
        assertEquals(RouteOrder.CarryHome(Homeward.IntoVpn), choice.on(RouteEvent.Found(0, RouteLeads.Elsewhere)))
    }

    /** No VPN, or one that may be gone around: the platform's route is followed as before. */
    @Test
    fun withoutAVpnTheSettingSaysNothing() {
        for (into in listOf(IntoVpn.WhenBetter, IntoVpn.OnceItAnswers)) {
            val choice = choice(into = into)
            choice.carries(WIFI, Seat.Platform, system = up(MOBILE))
            assertEquals(Homeward.Named, choice.homeward)
            choice.carries(MOBILE, Seat.Beside, system = up(WIFI))
            assertEquals(Homeward.WayBack, choice.homeward)
            val around = choice(around = AroundVpn.Allowed, into = into)
            around.carries(WIFI, Seat.Platform, system = up(VPN))
            assertEquals(Homeward.Named, around.homeward)
        }
    }

    @Test
    fun aWayIsBetterByAQuarterAndTenMilliseconds() {
        assertTrue(IntoVpn.isBetter(75.milliseconds, 100.milliseconds))
        assertFalse(IntoVpn.isBetter(76.milliseconds, 100.milliseconds))
        assertFalse(IntoVpn.isBetter(1.milliseconds, 10.milliseconds), "nobody notices nine milliseconds")
        assertTrue(IntoVpn.isBetter(10.milliseconds, 20.milliseconds))
        assertFalse(IntoVpn.isBetter(100.milliseconds, 20.milliseconds))
    }

    @Test
    fun aConfigSaysWhenItsConnectionsMoveIntoAVpn() {
        assertEquals<IntoVpn>(IntoVpn.WhenBetter, TransportConfig.Default.intoVpn())
        assertEquals<IntoVpn>(
            IntoVpn.OnceItAnswers,
            TransportConfig.Default
                .withIntoVpn(IntoVpn.OnceItAnswers)
                .withSlowStep(TransportConfig.Default.slowStep)
                .intoVpn(),
        )
    }

    @Test
    fun nothingGoesBesideAVpn() {
        val choice = choice()
        choice.on(RouteEvent.Beside(listOf(MOBILE)))
        choice.carries(VPN, Seat.Platform, PathAnswers.Silent(1), up(VPN))
        assertEquals(RouteOrder.Renew(1), choice.next())
    }

    @Test
    fun aProtocolThatMayGoAroundAVpnLeavesASilentOneForANetworkBesideIt() {
        val choice = choice(around = AroundVpn.Allowed)
        choice.on(RouteEvent.Beside(listOf(MOBILE)))
        choice.carries(VPN, Seat.Platform, PathAnswers.InTime, up(VPN))
        assertEquals(RouteOrder.Nothing, choice.next(), "a VPN that answers is not left")
        choice.carries(VPN, Seat.Platform, PathAnswers.Silent(1), up(VPN))
        assertEquals(RouteOrder.CarryBeside(MOBILE), choice.next())
    }

    @Test
    fun anEndReplacedOnAnotherNetworkEndsItsStop() {
        val choice = choice()
        choice.carries(WIFI, Seat.Platform, PathAnswers.Silent(1))
        choice.on(RouteEvent.Replaced(1))
        assertEquals(RouteOrder.Nothing, choice.next())
        choice.carries(WIFI, Seat.Platform, PathAnswers.Silent(2))
        assertEquals(RouteOrder.Renew(2), choice.next())
    }

    /** The platform's route went elsewhere and came back: one who moves by itself stays, and an offer that went out goes on. */
    @Test
    fun aRouteThatCameBackIsStayedOnUnlessAnOfferWentOut() {
        for ((turn, order) in listOf(Turn.OnMyOwn to RouteOrder.Stay, BY_OFFER to RouteOrder.Nothing)) {
            val choice = choice(turn)
            assertEquals(RouteOrder.CarryHome(Homeward.Named), choice.on(RouteEvent.Found(0, RouteLeads.Elsewhere)))
            assertEquals(order, choice.on(RouteEvent.Found(0, RouteLeads.Here)))
            assertEquals(RouteOrder.Nothing, choice.on(RouteEvent.Found(0, RouteLeads.Here)))
        }
    }

    /** Wi-Fi is silent, mobile was asked; the platform names mobile and Wi-Fi again: staying gave the move up, so the silence asks once more. */
    @Test
    fun aSilenceWhoseMoveWasGivenUpByStayingIsAskedAboutAgain() {
        val choice = choice()
        choice.carries(WIFI, Seat.Platform, PathAnswers.Silent(1))
        choice.on(RouteEvent.Beside(listOf(MOBILE)))
        assertEquals(RouteOrder.CarryBeside(MOBILE), choice.next())
        choice.on(RouteEvent.Found(0, RouteLeads.Elsewhere))
        assertEquals(RouteOrder.Stay, choice.on(RouteEvent.Found(0, RouteLeads.Here)))
        assertEquals(RouteOrder.CarryBeside(MOBILE), choice.next())
    }

    /** An end that begins to carry after the platform's route was looked for is compared with it once. */
    @Test
    fun anEndThatCarriesSinceIsUnjudgedUntilItWasLookedAt() {
        val choice = choice()
        choice.on(RouteEvent.Found(0, RouteLeads.Elsewhere))
        choice.carries(WIFI, Seat.Platform)
        assertEquals(false, choice.isUnjudged)
        choice.comesHome()
        assertEquals(true, choice.isUnjudged)
        choice.on(RouteEvent.Arrived(end, RouteLeads.Here))
        assertEquals(false, choice.isUnjudged)
        choice.goesBeside()
        assertEquals(false, choice.isUnjudged, "a network beside is where it is whatever the platform names")
    }

    /** Off the platform's route it is tried after 1 s, then after twice as long each time, to a minute. */
    @Test
    fun aRouteThatWasLeftIsTriedAgainAfterPausesThatDouble() {
        val choice = choice()
        choice.goesBeside()
        val waits =
            List(8) {
                val wait = choice.wakeSeconds()
                assertEquals(RouteOrder.CarryHome(Homeward.WayBack), choice.wakes())
                assertEquals(RouteOrder.Nothing, choice.on(RouteEvent.Time), "one time brings one try")
                wait
            }
        assertEquals(listOf<Long>(1, 2, 4, 8, 16, 32, 60, 60), waits)
    }

    @Test
    fun aRouteThatDoesNotHoldIsReturnedToEverLater() {
        val choice = choice()
        val waits =
            List(8) {
                choice.goesBeside()
                val wait = choice.wakeSeconds()
                choice.wakes()
                assertEquals(true, choice.wakeSeconds() <= 60)
                choice.comesHome()
                clock += 5 * SECOND
                wait
            }
        assertEquals(listOf<Long>(1, 4, 16, 64, 128, 256, 300, 300), waits)
    }

    /** A route that stops for a while now and then, and works in between, is tried at the first wait each time, and a late answer of its is waited out. */
    @Test
    fun aRouteThatWorksBetweenShortStopsIsReturnedToAtOnce() {
        val choice = choice()
        repeat(8) {
            val late = PathAnswers.Late(++stops)
            assertEquals(if (it == 0) late else PathAnswers.Unsettled(stops), choice.answersFor(late), "stop $it")
            choice.goesBeside()
            assertEquals(1, choice.wakeSeconds(), "the first wait after stop $it")
            choice.wakes()
            choice.comesHome()
            clock += 61 * SECOND
        }
        choice.on(RouteEvent.Beside(listOf(MOBILE)))
        choice.carries(WIFI, Seat.Platform, PathAnswers.Late(9))
        assertEquals(RouteOrder.Nothing, choice.next(), "a late answer was not waited out")
        choice.carries(WIFI, Seat.Platform, PathAnswers.Silent(9))
        assertEquals(RouteOrder.CarryBeside(MOBILE), choice.next())
        choice.carries(WIFI, Seat.Platform)
        choice.wakes()
        assertEquals(RouteWake.Never, choice.wake())
        assertEquals(PathAnswers.Late(10), choice.answersFor(PathAnswers.Late(10)), "a stop ten minutes ago still counts")
    }

    @Test
    fun aLongStopIsNotAShortOne() {
        val choice = choice()
        choice.goesBeside()
        repeat(5) { choice.wakes() }
        choice.comesHome()
        assertEquals(PathAnswers.Late(1), choice.answersFor(PathAnswers.Late(1)))
        clock += 61 * SECOND
        choice.goesBeside()
        assertEquals(64, choice.wakeSeconds())
    }

    /** What one network did says nothing of the next, and a word of the platform's that names something else starts over. */
    @Test
    fun anotherNetworkStartsTheTriesOver() {
        val choice = choice()
        choice.goesBeside()
        choice.wakes()
        choice.wakes()
        choice.carries(MOBILE, Seat.Beside, system = up(OTHER))
        assertEquals(1, choice.wakeSeconds())
        choice.carries(MOBILE, Seat.Beside, system = up(MOBILE))
        assertEquals(RouteWake.Never, choice.wake(), "the platform names what carries: there is no way back")
    }

    /** One question for the platform's words in two seconds, and one for all that came meanwhile; none for a route that answers. */
    @Test
    fun theFirstWordIsAskedForAtOnceAndTheRestTogether() {
        val choice = choice()
        assertEquals(RouteOrder.Nothing, choice.on(RouteEvent.Hint))
        choice.carries(WIFI, Seat.Platform, PathAnswers.Silent(1))
        assertEquals(RouteOrder.Ask, choice.on(RouteEvent.Hint))
        assertEquals(RouteWake.Never, choice.wake())
        repeat(5) { assertEquals(RouteOrder.Nothing, choice.on(RouteEvent.Hint)) }
        assertEquals(2, choice.wakeSeconds())
        assertEquals(RouteOrder.Ask, choice.wakes())
        assertEquals(RouteOrder.Nothing, choice.on(RouteEvent.Hint))
        choice.carries(WIFI, Seat.Platform)
        assertEquals(RouteWake.Never, choice.wake(), "a question owed to a route that answers")
    }

    /** The platform goes to and fro every 100 ms: the first word brings an offer, and the rest one each time the pause is over, while it still names another. */
    @Test
    fun offersForAPlatformThatGoesToAndFroAreEverFurtherApart() {
        val choice = choice(BY_OFFER)
        val offers = ArrayList<Long>()
        var where = RouteLeads.Elsewhere
        while (clock <= 61 * SECOND) {
            if (choice.on(RouteEvent.Time) is RouteOrder.CarryHome) offers += clock / SECOND
            if (choice.on(RouteEvent.Found(0, where)) is RouteOrder.CarryHome) offers += clock / SECOND
            where = if (where == RouteLeads.Elsewhere) RouteLeads.Here else RouteLeads.Elsewhere
            clock += SECOND / 10
        }
        assertEquals(listOf<Long>(0, 1, 3, 7, 15, 31, 61), offers)
    }

    @Test
    fun anOfferThatWaitsIsMadeInItsTimeAndNotIfTheRouteCameBack() {
        val choice = choice(BY_OFFER)
        assertEquals(RouteOrder.Tell, choice.on(RouteEvent.Untold(ToTell.AnEnd)))
        assertEquals(RouteOrder.Nothing, choice.on(RouteEvent.Found(0, RouteLeads.Elsewhere)))
        assertEquals(1, choice.wakeSeconds())
        assertEquals(RouteOrder.Nothing, choice.on(RouteEvent.Untold(ToTell.AnEnd)))
        assertEquals(RouteOrder.CarryHome(Homeward.Named), choice.wakes(), "one offer for both")
        assertEquals(RouteWake.Never, choice.wake())
        assertEquals(RouteOrder.Nothing, choice.on(RouteEvent.Found(0, RouteLeads.Elsewhere)))
        assertEquals(2, choice.wakeSeconds())
        choice.on(RouteEvent.Found(0, RouteLeads.Here))
        assertEquals(RouteWake.Never, choice.wake(), "nobody wants it any more")
    }

    /** One that lost its path offers at once, whatever waits here. That offer is one like the others. */
    @Test
    fun anOfferForAnotherReasonTakesThePlaceOfTheOneThatWaits() {
        val choice = choice(BY_OFFER)
        choice.on(RouteEvent.Untold(ToTell.AnEnd))
        choice.on(RouteEvent.Untold(ToTell.AnEnd))
        clock += SECOND / 2
        choice.on(RouteEvent.Offered)
        assertEquals(RouteWake.Never, choice.wake())
        assertEquals(RouteOrder.Nothing, choice.on(RouteEvent.Untold(ToTell.AnEnd)))
        assertEquals(2, choice.wakeSeconds())
    }

    /** After the longest pause without an offer the next waits for nothing, and the pauses begin again. */
    @Test
    fun offersThatWereLongAgoCountNoMore() {
        val choice = choice(BY_OFFER)
        repeat(3) {
            choice.on(RouteEvent.Untold(ToTell.AnEnd))
            if (choice.wake() is RouteWake.At) choice.wakes()
        }
        clock += 30 * SECOND
        assertEquals(RouteOrder.Tell, choice.on(RouteEvent.Untold(ToTell.AnEnd)))
        assertEquals(RouteOrder.Nothing, choice.on(RouteEvent.Untold(ToTell.AnEnd)))
        assertEquals(1, choice.wakeSeconds())
    }

    /** An offer costs the peer a round of checks, so an answer that is only late is none; a silence is, at once, whatever was offered before. */
    @Test
    fun aLateAnswerIsNoReasonForAnOfferAndASilenceWaitsForNoPause() {
        val choice = choice(BY_OFFER)
        choice.on(RouteEvent.Beside(listOf(MOBILE)))
        choice.on(RouteEvent.Untold(ToTell.AnEnd))
        choice.carries(WIFI, Seat.Platform, PathAnswers.Late(1))
        assertEquals(RouteOrder.Nothing, choice.next())
        choice.carries(WIFI, Seat.Platform, PathAnswers.Silent(1))
        assertEquals(RouteOrder.CarryBeside(MOBILE), choice.next())
    }

    internal companion object {
        const val SECOND = 1_000_000_000L
        val WIFI = NetworkId.Link(NetworkKind.Wifi, 1L)
        val MOBILE = NetworkId.Link(NetworkKind.Cellular, 2L)
        val OTHER = NetworkId.Link(NetworkKind.Ethernet, 4L)
        val VPN = NetworkId.Link(NetworkKind.Vpn(emptySet()), 3L)

        fun up(network: NetworkId): NetworkState = NetworkState.Routable(network, InternetAccess.Observed.Confirmed)
    }
}

/** WebRTC's numbers. */
internal val BY_OFFER = Turn.ByOffer(1.seconds, 30.seconds)

/** QUIC's numbers. */
internal val TEST_PAUSES = RoutePauses(1.seconds, 1.minutes, 5.minutes, 10.minutes, 15.seconds, 15.seconds, 2.seconds)
