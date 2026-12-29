package com.ditchoom.testkit.net

import com.ditchoom.transport.InternalSocketApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The two networks of a phone. */
@InternalSocketApi
public enum class PhoneNetwork { Wifi, Mobile }

/** What a network carries. */
@InternalSocketApi
public enum class Carriage {
    Both,

    /** Nothing, either way, and says nothing of it. */
    Nothing,

    /** What the peer sends arrives; what we send does not. */
    OnlyInward,
}

/** What the system names as its default network. */
@InternalSocketApi
public sealed interface SystemSays {
    public data object NoNetwork : SystemSays

    public class Uses(
        public val network: PhoneNetwork,
    ) : SystemSays
}

/**
 * A connection of one protocol whose client is a phone with two networks, on virtual time: what a protocol's own tests give a [RouteScenario].
 * It begins on Wi-Fi, both networks carrying, the system naming Wi-Fi, an app that sends and is answered several times a second, and mobile
 * there as soon as it is asked for.
 */
@InternalSocketApi
public interface TwoNetworks {
    public fun becomes(
        network: PhoneNetwork,
        carriage: Carriage,
    )

    public fun says(what: SystemSays)

    /** The peer sends on its own too, so that what is lost on our way only is seen. */
    public fun peerSendsOnItsOwn()

    /** The peer is reached at, or seen from, another address from now on, as far as the protocol has that. */
    public fun peerMoves()

    public suspend fun runFor(time: Duration)

    /** Nobody runs the client's process for [time]; the network goes on. */
    public suspend fun processStops(time: Duration)

    /** Which network carries. */
    public val carries: PhoneNetwork

    /** How many answers the app has had. */
    public val answers: Int

    /** How many times an end of ours was opened beside the one that carried: an id, a port or an offer each. */
    public val tries: Int

    /** How many times mobile was asked for, and given back. */
    public val mobileAsked: Int
    public val mobileGivenBack: Int

    /** Why the connection is over, or that it is not. */
    public val end: ScenarioEnd
}

/** Whether a connection of [TwoNetworks] still stands. */
@InternalSocketApi
public sealed interface ScenarioEnd {
    public data object Open : ScenarioEnd

    public class Over(
        public val why: String,
    ) : ScenarioEnd
}

/** A protocol's own numbers: what it needs at most, and may cost at most. */
@InternalSocketApi
public class RouteBounds(
    /** From the last answer over a silent network until the app is answered over the other. */
    public val leaves: Duration,
    /** The same where only what we send is lost. */
    public val leavesOneWay: Duration,
    /** From Wi-Fi carrying again until it carries the connection, mobile having carried for less than a minute. */
    public val returns: Duration,
    /** From a network carrying again after both were gone, and the system naming it, until the app is answered. */
    public val answersAgain: Duration,
    /** Ends opened in fifty flaps of Wi-Fi in 25 minutes. */
    public val triesInFiftyFlaps: Int,
)

/** One line of the table of what a phone's networks do, with what must hold for every protocol; only [RouteBounds] differ. */
@InternalSocketApi
public enum class RouteScenario {
    WifiGoneAndTheSystemSaysSo {
        override suspend fun TwoNetworks.play(within: RouteBounds) {
            becomes(PhoneNetwork.Wifi, Carriage.Nothing)
            says(SystemSays.Uses(PhoneNetwork.Mobile))
            carriedBy(PhoneNetwork.Mobile, within.leaves)
        }
    },

    WifiSilentWhileTheSystemCallsItGood {
        override suspend fun TwoNetworks.play(within: RouteBounds) {
            becomes(PhoneNetwork.Wifi, Carriage.Nothing)
            carriedBy(PhoneNetwork.Mobile, within.leaves)
        }
    },

    MobileWentBadAndWifiIsBack {
        override suspend fun TwoNetworks.play(within: RouteBounds) {
            becomes(PhoneNetwork.Wifi, Carriage.Nothing)
            carriedBy(PhoneNetwork.Mobile, within.leaves)
            runFor(5.seconds)
            becomes(PhoneNetwork.Wifi, Carriage.Both)
            becomes(PhoneNetwork.Mobile, Carriage.Nothing)
            carriedBy(PhoneNetwork.Wifi, within.returns)
            runFor(30.seconds)
            expect(mobileGivenBack == mobileAsked) { "mobile was asked for $mobileAsked times and given back $mobileGivenBack times" }
        }
    },

    BothGoneForFiveSeconds {
        override suspend fun TwoNetworks.play(within: RouteBounds) = bothGone(5.seconds, within)
    },

    BothGoneForTwentyFiveSeconds {
        override suspend fun TwoNetworks.play(within: RouteBounds) = bothGone(25.seconds, within)
    },

    WifiFlapsFiftyTimes {
        override suspend fun TwoNetworks.play(within: RouteBounds) {
            repeat(50) {
                becomes(PhoneNetwork.Wifi, Carriage.Nothing)
                runFor(10.seconds)
                becomes(PhoneNetwork.Wifi, Carriage.Both)
                runFor(20.seconds)
            }
            println("[routes] $name: $tries ends opened")
            expect(tries <= within.triesInFiftyFlaps) { "$tries ends were opened, at most ${within.triesInFiftyFlaps} are meant" }
        }
    },

    ThePeerMovesInTheSameMoment {
        override suspend fun TwoNetworks.play(within: RouteBounds) {
            peerMoves()
            becomes(PhoneNetwork.Wifi, Carriage.Nothing)
            carriedBy(PhoneNetwork.Mobile, within.leaves)
        }
    },

    TheProcessStopsForTenSeconds {
        override suspend fun TwoNetworks.play(within: RouteBounds) {
            becomes(PhoneNetwork.Wifi, Carriage.Nothing)
            runFor(300.milliseconds)
            becomes(PhoneNetwork.Wifi, Carriage.Both)
            val before = tries
            processStops(10.seconds)
            runFor(5.seconds)
            expect(tries == before) { "Wi-Fi was left before it was asked again" }
            answered(within.leaves)
        }
    },

    WifiCarriesOnlyInward {
        override suspend fun TwoNetworks.play(within: RouteBounds) {
            peerSendsOnItsOwn()
            runFor(2.seconds)
            becomes(PhoneNetwork.Wifi, Carriage.OnlyInward)
            carriedBy(PhoneNetwork.Mobile, within.leavesOneWay)
        }
    }, ;

    protected abstract suspend fun TwoNetworks.play(within: RouteBounds)

    /** Runs this line [on] a connection that has just begun. Fails unless it holds [within] the protocol's numbers. */
    public suspend fun run(
        on: TwoNetworks,
        within: RouteBounds,
    ) {
        on.runFor(3.seconds)
        on.expect(on.answers > 0) { "nobody was answered while all was well" }
        on.play(within)
        on.runFor(3.seconds)
        on.answered(within.answersAgain)
    }

    protected suspend fun TwoNetworks.bothGone(
        time: Duration,
        within: RouteBounds,
    ) {
        becomes(PhoneNetwork.Wifi, Carriage.Nothing)
        becomes(PhoneNetwork.Mobile, Carriage.Nothing)
        says(SystemSays.NoNetwork)
        runFor(time)
        becomes(PhoneNetwork.Mobile, Carriage.Both)
        says(SystemSays.Uses(PhoneNetwork.Mobile))
        carriedBy(PhoneNetwork.Mobile, within.answersAgain)
    }

    /** The app is answered over [network] in [time]. */
    protected suspend fun TwoNetworks.carriedBy(
        network: PhoneNetwork,
        time: Duration,
    ) {
        val before = answers
        var waited = Duration.ZERO
        while (carries != network || answers <= before + 1) {
            expect(waited < time) { "after $waited $carries carries and ${answers - before} answers came, not over $network" }
            runFor(STEP)
            waited += STEP
        }
        println("[routes] $name: over $network after $waited")
    }

    /** The app is answered in [time], whatever carries. */
    protected suspend fun TwoNetworks.answered(time: Duration) {
        val before = answers
        var waited = Duration.ZERO
        while (answers == before) {
            expect(waited < time) { "no answer for $waited" }
            runFor(STEP)
            waited += STEP
        }
    }

    protected fun TwoNetworks.expect(
        holds: Boolean,
        what: () -> String,
    ) {
        val end = end
        if (end is ScenarioEnd.Over) throw AssertionError("$name: the connection is over: ${end.why}")
        if (!holds) throw AssertionError("$name: ${what()}")
    }

    private companion object {
        val STEP = 100.milliseconds
    }
}
