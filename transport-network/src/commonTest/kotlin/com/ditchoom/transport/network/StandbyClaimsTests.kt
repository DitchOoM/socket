@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.address.AroundVpn
import com.ditchoom.network.BlockReason
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.network.NetworkUse
import com.ditchoom.network.StandbyLink
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.BesideDefault
import com.ditchoom.transport.NetworkPin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** When another radio's network is claimed, kept and given back, on a clock the test sets: no socket, coroutine or platform. */
class StandbyClaimsTests {
    private val radios = FakeRadios()
    private var time = Duration.ZERO
    private val clock =
        object : Clock {
            override fun now() = Nanos(time.inWholeNanoseconds)

            override suspend fun sleepUntil(time: Nanos): Unit = throw AssertionError("the claims wait for nothing themselves")
        }

    @Test
    fun nothingIsAskedWhileTheWayAnswersOrNothingIsKnownOfIt() {
        val claims = Protocol(StandbyLink.OnDemand)
        claims.looks(PathAnswers.InTime)
        claims.looks(PathAnswers.Unsettled(1))
        assertEquals(emptyList(), radios.claimed)
    }

    @Test
    fun aLateAnswerClaimsTheOtherRadioAndAnAnswerInTimeGivesItBack() {
        for ((on, other) in listOf(WIFI to NetworkKind.Cellular, ETHERNET to NetworkKind.Cellular, MOBILE to NetworkKind.Wifi)) {
            val asked = FakeRadios()
            val claims = Protocol(StandbyLink.OnDemand, asked)
            claims.on = on
            claims.looks(PathAnswers.Late(1))
            claims.looks(PathAnswers.Silent(1))
            assertEquals(listOf<NetworkKind.Radio>(other), asked.claimed, "beside $on")
            claims.looks(PathAnswers.Unsettled(1))
            assertEquals(0, asked.released)
            claims.looks(PathAnswers.InTime)
            assertEquals(1, asked.released)
        }
    }

    /** The other network came: the protocol opens its socket there, and keeps the claim while that is under way, carries, or is on its way back. */
    @Test
    fun theClaimLastsWhileASocketIsOnItsNetwork() {
        val claims = Protocol(StandbyLink.OnDemand)
        claims.looks(PathAnswers.Late(1))
        assertSame(StandbyNow.Unattached, claims.attached())
        radios.attach()
        assertEquals<NetworkId>(MOBILE, assertIs<StandbyNow.Attached>(claims.attached()).network)
        claims.cellular = RadioUse.Beside
        claims.looks(PathAnswers.InTime)
        claims.cellular = RadioUse.Carries
        time += 5.minutes
        claims.looks(PathAnswers.InTime)
        assertEquals(0, radios.released)
        claims.cellular = RadioUse.None
        claims.looks(PathAnswers.InTime)
        assertEquals(1, radios.released)
        // It carried, so it was not needless: the next late answer asks at once.
        claims.looks(PathAnswers.Late(2))
        assertEquals(2, radios.claimed.size)
    }

    @Test
    fun aClaimThatDoesNotCarryEndsAtItsLimitAndIsNotMadeAgainForTheSameStop() {
        val claims = Protocol(StandbyLink.OnDemand)
        claims.looks(PathAnswers.Silent(1))
        assertEquals(listOf<HoldWait>(HoldWait.AtMost(CLAIM_LIMIT)), claims.waits)
        time += CLAIM_LIMIT - 1.milliseconds
        claims.looks(PathAnswers.Silent(1))
        assertEquals(0, radios.released)
        time += 1.milliseconds
        claims.looks(PathAnswers.Silent(1))
        assertEquals(1, radios.released)
        claims.looks(PathAnswers.Silent(1))
        assertEquals(1, radios.claimed.size, "claimed again for the same stop")
        claims.looks(PathAnswers.Silent(2))
        assertEquals(2, radios.claimed.size, "a new silence asks whatever the pace says")
    }

    @Test
    fun newsOfThePlatformOpensTheClaimAgain() {
        val claims = Protocol(StandbyLink.OnDemand)
        claims.looks(PathAnswers.Silent(1))
        time += CLAIM_LIMIT
        claims.looks(PathAnswers.Silent(1))
        claims.claims.renewed()
        claims.looks(PathAnswers.Silent(1))
        assertEquals(2, radios.claimed.size)
    }

    /** One radio, one pace: what one protocol's claim found needless holds back the next late answer of another's. */
    @Test
    fun everyProtocolOfTheProcessKeepsToOnePace() {
        val one = Protocol(StandbyLink.OnDemand)
        val another = Protocol(StandbyLink.OnDemand)
        one.looks(PathAnswers.Late(1))
        time += 1.seconds
        one.looks(PathAnswers.InTime)
        another.looks(PathAnswers.Late(1))
        assertEquals(1, radios.claimed.size, "the other protocol claimed within the pause")
        another.looks(PathAnswers.Silent(1))
        assertEquals(2, radios.claimed.size, "a silent way waits for no pause")
        another.looks(PathAnswers.InTime)
        time += 2.minutes - 1.milliseconds
        one.looks(PathAnswers.Late(2))
        assertEquals(2, radios.claimed.size)
        time += 1.milliseconds
        one.looks(PathAnswers.Late(2))
        assertEquals(3, radios.claimed.size)
    }

    @Test
    fun besideAVpnNothingIsClaimedAndWhatIsHeldIsLetGo() {
        val claims = Protocol(StandbyLink.OnDemand)
        claims.route = VPN
        claims.looks(PathAnswers.Silent(1))
        assertEquals(0, radios.claimed.size)
        claims.route = defaultRouteOf(NetworkState.Routable(WIFI, InternetAccess.Observed.Confirmed))
        claims.looks(PathAnswers.Silent(1))
        radios.attach()
        claims.cellular = RadioUse.Carries
        claims.finishesGiveUps = false
        claims.route = VPN
        claims.looks(PathAnswers.InTime)
        assertSame(StandbyNow.Unattached, claims.attached())
        claims.cellular = RadioUse.None
        claims.looks(PathAnswers.InTime)
        assertEquals(0, radios.released, "released while a move onto it was still under way")
        claims.finishesGiveUps = true
        claims.looks(PathAnswers.InTime)
        assertEquals(1, radios.released)
    }

    /** The word that lets a protocol around a VPN: a VPN is a default network like another. A network held back is held back in any case. */
    @Test
    fun besideAVpnThatMayBeLeftARadioIsClaimedAndKept() {
        val claims = Protocol(StandbyLink.OnDemand, around = AroundVpn.Allowed)
        claims.route = VPN
        claims.looks(PathAnswers.InTime)
        assertEquals(0, radios.claimed.size)
        claims.looks(PathAnswers.Silent(1))
        assertEquals(listOf<NetworkKind.Radio>(NetworkKind.Cellular), radios.claimed)
        radios.attach()
        assertIs<StandbyNow.Attached>(claims.attached())
        claims.route = HELD_BACK_ROUTE
        claims.looks(PathAnswers.Silent(1))
        assertEquals(1, radios.claimed.size)
        val kept = Protocol(StandbyLink.KeepReady, around = AroundVpn.Allowed)
        kept.route = VPN
        kept.looks(PathAnswers.InTime)
        assertEquals(1, radios.kept)
    }

    @Test
    fun offlineAndHeldBackAskNothing() {
        val claims = Protocol(StandbyLink.OnDemand)
        for (state in listOf(NetworkState.Offline, HELD_BACK, NetworkState.Unknown)) {
            claims.route = defaultRouteOf(state)
            claims.looks(PathAnswers.Silent(1))
        }
        assertEquals(0, radios.claimed.size)
        claims.route = DefaultRoute.Link
        claims.looks(PathAnswers.Silent(1))
        claims.route = defaultRouteOf(HELD_BACK)
        claims.looks(PathAnswers.Silent(1))
        assertEquals(1, radios.released, "kept while the platform holds the app back")
    }

    @Test
    fun whatTheUserForbidsIsNotClaimedAndWhatTurnsOutForbiddenIsGivenBack() {
        radios.ahead = RadioTerms.Said(NetworkUse.Forbidden)
        val claims = Protocol(StandbyLink.OnDemand)
        claims.looks(PathAnswers.Silent(1))
        assertEquals(0, radios.claimed.size)
        radios.ahead = RadioTerms.Said(NetworkUse.Home)
        claims.looks(PathAnswers.Silent(2))
        radios.attach(RadioTerms.Said(NetworkUse.Forbidden))
        assertSame(StandbyNow.Unattached, claims.attached())
        claims.looks(PathAnswers.Silent(2))
        assertEquals(1, radios.released)
    }

    @Test
    fun notRoamingMeansKnownToBeAtHome() {
        for ((terms, most) in listOf(
            RadioTerms.RoamingUnsaid to 0,
            RadioTerms.Said(NetworkUse.Roaming) to 0,
            RadioTerms.Said(NetworkUse.Home) to 1,
        )) {
            val asked = FakeRadios().apply { ahead = terms }
            Protocol(StandbyLink.OnDemandNotRoaming, asked).looks(PathAnswers.Silent(1))
            assertEquals(most, asked.claimed.size)
        }
    }

    @Test
    fun theDefaultLinkAloneAsksNothing() {
        Protocol(StandbyLink.DefaultLinkOnly).looks(PathAnswers.Silent(1))
        assertEquals(0, radios.claimed.size)
    }

    /** Kept from the start, let go beside a VPN and held again after it, released once the application asks for something else. */
    @Test
    fun aLinkKeptReadyIsHeldUntilTheApplicationLetsItGo() {
        val claims = Protocol(StandbyLink.KeepReady)
        claims.looks(PathAnswers.InTime)
        assertEquals(listOf<HoldWait>(HoldWait.WhileKept), claims.waits)
        time += 60.minutes
        claims.looks(PathAnswers.InTime)
        assertEquals(1 to 0, radios.kept to radios.released)
        claims.route = VPN
        claims.looks(PathAnswers.InTime)
        assertEquals(1 to 1, radios.kept to radios.released)
        claims.route = DefaultRoute.Link
        claims.looks(PathAnswers.InTime)
        assertEquals(2 to 1, radios.kept to radios.released)
        claims.claims.wants(StandbyLink.OnDemand)
        claims.looks(PathAnswers.InTime)
        assertEquals(2 to 2, radios.kept to radios.released)
    }

    @Test
    fun keepingIsGrantedOnlyWhereALinkCanBeHeld() {
        val refused = FakeRadios().apply { standing = StandbyGrant.NotHeld }
        val claimable = object : StandbySource.Claimable by radios {}
        val sources = listOf(StandbySource.None to false, claimable to false, refused to false, radios to true)
        for ((source, granted) in sources) {
            assertEquals(if (granted) StandbyGrant.Granted else StandbyGrant.NotHeld, source.grants(StandbyLink.KeepReady))
            for (link in listOf(StandbyLink.OnDemand, StandbyLink.OnDemandNotRoaming, StandbyLink.DefaultLinkOnly)) {
                assertEquals(StandbyGrant.Granted, source.grants(link))
            }
        }
    }

    @Test
    fun theEndReleasesWhatIsHeldOnce() {
        val claims = Protocol(StandbyLink.OnDemand)
        claims.looks(PathAnswers.Silent(1))
        repeat(2) { claims.claims.release() }
        assertEquals(1, radios.released)
        assertEquals(1, claims.left)
        // It carried nothing: the process pauses.
        Protocol(StandbyLink.OnDemand).looks(PathAnswers.Late(1))
        assertEquals(1, radios.claimed.size)
    }

    /** What a protocol tells its claims; it finishes each give-up at once unless told otherwise. */
    private inner class Protocol(
        link: StandbyLink,
        source: StandbySource.Claimable = radios,
        around: AroundVpn = AroundVpn.Never,
    ) {
        var on: NetworkId = WIFI
        var route: DefaultRoute = DefaultRoute.Link
        var cellular = RadioUse.None
        var finishesGiveUps = true
        val waits = ArrayList<HoldWait>()
        var left = 0
        private var givenUp = 0L
        private var finished = 0L
        private var path: PathAnswers = PathAnswers.InTime

        private val byHand =
            object : HoldWatcher {
                override fun watch(
                    hold: StandbyHold<*>,
                    wait: HoldWait,
                ) {
                    waits += wait
                }

                override fun leave(hold: StandbyHold<*>) {
                    left++
                }
            }

        val claims = StandbyClaims(source, byHand, around, clock) { ++givenUp }.also { it.wants(link) }

        fun looks(path: PathAnswers) {
            this.path = path
            claims.ask(facts())
            claims.settle(facts())
        }

        fun attached(): StandbyNow = claims.attached(facts())

        private fun facts(): StandbyFacts {
            if (finishesGiveUps) finished = givenUp
            return StandbyFacts(path, route, on, cellular, RadioUse.None, finished)
        }
    }

    private companion object {
        val WIFI = NetworkId.Link(NetworkKind.Wifi, 1)
        val MOBILE = NetworkId.Link(NetworkKind.Cellular, 2)
        val ETHERNET = NetworkId.Link(NetworkKind.Ethernet, 3)
        val VPN = defaultRouteOf(NetworkState.Routable(NetworkId.Link(NetworkKind.Vpn(), 4), InternetAccess.Observed.Confirmed))
        val HELD_BACK = NetworkState.Routable(WIFI, InternetAccess.Observed.Blocked(BlockReason.Suspended))
        val HELD_BACK_ROUTE = defaultRouteOf(HELD_BACK)
    }
}

/** The radios of a device whose networks a test attaches by hand: mobile, or Wi-Fi, comes to every claim alike. */
internal class FakeRadios : StandbySource.Holdable {
    private val state = MutableStateFlow<StandbyNow>(StandbyNow.Unattached)
    val claimed = ArrayList<NetworkKind.Radio>()
    var kept = 0
    var released = 0
    var ahead: RadioTerms = RadioTerms.Said(NetworkUse.Home)
    var standing = StandbyGrant.Granted

    override val pace = StandbyPace()

    override fun useAhead(radio: NetworkKind.Radio): RadioTerms = ahead

    override fun standing(): StandbyGrant = standing

    override fun <R : NetworkKind.Radio> claim(
        beside: BesideDefault.May,
        radio: R,
    ): StandbyHold<R> {
        claimed += radio
        return Hold()
    }

    override fun keep(beside: BesideDefault.May): StandbyHold<NetworkKind.Cellular> {
        kept++
        return Hold()
    }

    fun attach(terms: RadioTerms = RadioTerms.Said(NetworkUse.Home)) {
        state.value = StandbyNow.Attached(NetworkId.Link(NetworkKind.Cellular, 2), NetworkPin.Handle(2), terms)
    }

    fun detach() {
        state.value = StandbyNow.Unattached
    }

    private inner class Hold<R : NetworkKind.Radio> : StandbyHold<R> {
        override fun now(): StandbyNow = state.value

        override val changes: Flow<StandbyNow> = state

        override fun release() {
            released++
        }
    }
}
