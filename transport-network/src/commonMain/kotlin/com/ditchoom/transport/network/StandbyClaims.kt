@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.transport.network

import com.ditchoom.address.AroundVpn
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.StandbyLink
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.after
import com.ditchoom.transport.BesideDefault
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * How long another network is waited for: 30 s. Mobile data switched on is usable after 1.0 to 2.3 s (11 times on one
 * phone), and can take many seconds while the phone moves.
 */
@EngineApi
val CLAIM_LIMIT: Duration = 30.seconds

/**
 * How the way a protocol uses answers, by the protocol's own measure. Each time it stops answering is one more [Stopped.stop]: a way whose
 * answers are late and that then falls silent stopped once.
 */
@EngineApi
sealed interface PathAnswers {
    /** The peer answers on it in time. */
    data object InTime : PathAnswers

    /** Every other word: [stop] counts how many times the way stopped answering, this one included if it is one. */
    sealed interface Stopped : PathAnswers {
        val stop: Long
    }

    /**
     * Nothing shows that it carries, and nothing asks for another network: a way not heard on yet, or one that could not be left for
     * another. Nothing is claimed for it, and what is claimed is kept.
     */
    @Value
    class Unsettled(
        override val stop: Long,
    ) : Stopped

    /** An answer is late: worth asking another network at once, as often as [StandbyPace] allows. */
    @Value
    class Late(
        override val stop: Long,
    ) : Stopped

    /** It does not answer: another network is asked whatever [StandbyPace] says. */
    @Value
    class Silent(
        override val stop: Long,
    ) : Stopped
}

/** What a protocol's sockets do with the network of one radio. */
@EngineApi
enum class RadioUse {
    /** No socket was opened on it. */
    None,

    /** A socket on it is there, or on its way, beside the one that carries. */
    Beside,

    /** Its socket carries. */
    Carries,
}

/** What a protocol knows as it looks at its [StandbyClaims]. */
@EngineApi
class StandbyFacts(
    /** How the way that carries answers. */
    val path: PathAnswers,
    /** What the platform's default network is ([defaultRouteOf]). */
    val route: DefaultRoute,
    /** The network that carries, as the monitor names it. */
    val on: NetworkId,
    val cellular: RadioUse,
    val wifi: RadioUse,
    /** The number of the last give-up the protocol has finished (what its `giveUp` answered): no move it gave up then is under way any more. 0 before the first. */
    val gaveUp: Long,
)

/** Whether [StandbyClaims.settle] gave a claim back. */
@EngineApi
enum class Settled { Unchanged, GivenBack }

/**
 * When a connection asks for the network of the device's other radio, and when it gives it back: under [StandbyLink.OnDemand] once an
 * answer is late or the path is silent, until the default network answers again, or [CLAIM_LIMIT] if the other one does not carry by then;
 * under [StandbyLink.KeepReady] for as long as the application says so. It holds no socket and moves nothing: the protocol opens its
 * socket on what is [attached], judges by its own probes which way is better, and says so with the next [StandbyFacts].
 *
 * It keeps no time, coroutine or thread of its own. One owner calls it, one call at a time; it calls [source], [watcher], [clock] and [giveUp]
 * back within the call. At each wake (news of the path, a change of the default network, [watcher]):
 *
 * 1. [ask], then use what is [attached];
 * 2. [settle], with what is so after that.
 *
 * [giveUp] has the protocol give up every move onto a claimed network that does not carry yet, and answers which give-up of the protocol's
 * that was, counted up from 1. Once [StandbyFacts.gaveUp] says it is finished, and no socket is left on the network, that is released.
 *
 * Beside a VPN, or a network that may be one, nothing is held unless the protocol, or its app, said [AroundVpn.Allowed]: what the connection
 * sends stays in the tunnel.
 */
@EngineApi
@ExperimentalSansIoApi
class StandbyClaims(
    private val source: StandbySource.Claimable,
    private val watcher: HoldWatcher,
    private val around: AroundVpn,
    private val clock: Clock = SleeplessClock,
    private val giveUp: () -> Long,
) {
    /** Whether another network may be claimed for the stop that stands. */
    private sealed interface Claims {
        data object Open : Claims

        /** The claim for [stop] was given back unused: none again until the next one, or news from the platform. */
        class GivenBack(
            val stop: Long,
        ) : Claims
    }

    private val cellular = RadioSlot(NetworkKind.Cellular, watcher)
    private val wifi = RadioSlot(NetworkKind.Wifi, watcher)
    private var claims: Claims = Claims.Open

    /** What the application asked for last. */
    private var link: StandbyLink = StandbyLink.DefaultLinkOnly

    /**
     * The application asks for [link] from now on: at the connection's start, and at each change. Any but [StandbyLink.KeepReady] lets
     * go what is held; one that carries is released once the protocol is back on the default network.
     */
    fun wants(link: StandbyLink) {
        this.link = link
        when (link) {
            is StandbyLink.KeepReady -> Unit
            is StandbyLink.OnDemand, is StandbyLink.OnDemandNotRoaming, is StandbyLink.DefaultLinkOnly -> letGo()
        }
    }

    /**
     * The default network is [route]: where nothing may be held beside it (a VPN), everything held is let go; beside any other a cellular link the application
     * keeps is held, again once the VPN is gone. [ask] does this too: call it alone where there is no path to judge yet, or one to leave first.
     */
    fun over(route: DefaultRoute): Settled =
        when (val beside = around.beside(route)) {
            is BesideDefault.May ->
                Settled.Unchanged.also {
                    when (link) {
                        is StandbyLink.KeepReady ->
                            when (source) {
                                is StandbySource.Holdable -> keep(source, beside)
                                // Refused where it was asked for ([grants]).
                                is StandbySource.Claimable -> Unit
                            }
                        is StandbyLink.OnDemand, is StandbyLink.OnDemandNotRoaming, is StandbyLink.DefaultLinkOnly -> Unit
                    }
                }
            is BesideDefault.No ->
                if (cellular.usable() || wifi.usable()) {
                    letGo()
                    Settled.GivenBack
                } else {
                    Settled.Unchanged
                }
        }

    /**
     * Cellular is held for as long as the application keeps it, by a claim without a limit: one made for a late answer, or let
     * go before, is replaced by it, and released only then, so the network stays. Wi-Fi held for a late answer stays a hold
     * of its own.
     */
    private fun keep(
        source: StandbySource.Holdable,
        beside: BesideDefault.May,
    ) {
        when (cellular.holding) {
            is Holding.Held -> Unit
            is Holding.Leaving, is Holding.Brief, is Holding.NotHeld -> cellular.keeps(source.keep(beside))
        }
    }

    private fun letGo() {
        val at = giveUp()
        cellular.leaves(at)
        wifi.leaves(at)
    }

    /** The platform names another default network than before, or another state of it: a claim given back may be made again. */
    fun renewed() {
        claims = Claims.Open
    }

    /**
     * The network of another radio than the one that carries is claimed for a path that does not answer in time, for as long as that lasts,
     * unless the application asks for none. None is where nothing may go beside the VPN, nor offline, as in airplane mode, when the platform names a network once it
     * has one, nor while it holds the app back, nor when the user is known to forbid that radio's network ([StandbySource.Claimable.useAhead]).
     * An answer that is only late claims no more often than [StandbyPace] allows; a silent path always may.
     */
    fun ask(facts: StandbyFacts) {
        over(facts.route)
        val stopped =
            when (val path = facts.path) {
                is PathAnswers.InTime, is PathAnswers.Unsettled -> return
                is PathAnswers.Late -> path
                is PathAnswers.Silent -> path
            }
        val beside =
            when (val route = facts.route) {
                is DefaultRoute.Offline, is DefaultRoute.HeldBack -> return
                is DefaultRoute.Link, is DefaultRoute.Tunnel, is DefaultRoute.Unnamed ->
                    when (val answer = around.beside(route)) {
                        is BesideDefault.May -> answer
                        is BesideDefault.No -> return
                    }
            }
        when (val c = claims) {
            is Claims.Open -> Unit
            is Claims.GivenBack -> if (c.stop == stopped.stop) return
        }
        when (link) {
            is StandbyLink.KeepReady, is StandbyLink.DefaultLinkOnly -> return
            is StandbyLink.OnDemand, is StandbyLink.OnDemandNotRoaming -> Unit
        }
        if (stopped is PathAnswers.Late && source.pace.lateClaim(clock.now()) == LateClaim.Paused) return
        val slot = slotFor(facts)
        if (slot.holding is Holding.Brief) return
        if (link.takes(source.useAhead(slot.radio)) == MayMove.No) {
            claims = Claims.GivenBack(stopped.stop)
            return
        }
        claim(slot, beside)
    }

    private fun <R : NetworkKind.Radio> claim(
        slot: RadioSlot<R>,
        beside: BesideDefault.May,
    ) {
        val hold =
            when (val h = slot.holding) {
                is Holding.Held, is Holding.Brief -> return
                is Holding.Leaving -> h.hold
                is Holding.NotHeld -> source.claim(beside, slot.radio)
            }
        // Its time runs on while the device sleeps or the app is suspended: a claim made before is given back at the first look after.
        val at = clock.now()
        slot.borrows(hold, at, at.after(CLAIM_LIMIT))
    }

    /** The radio that carries, else the one beside the network that does: Wi-Fi beside cellular, cellular beside any other. */
    private fun slotFor(facts: StandbyFacts): RadioSlot<*> {
        val on = facts.on
        return when {
            facts.cellular == RadioUse.Carries -> cellular
            facts.wifi == RadioUse.Carries -> wifi
            on is NetworkId.Link && on.kind == NetworkKind.Cellular -> wifi
            else -> cellular
        }
    }

    /**
     * The network the connection may move onto now, or [StandbyNow.Unattached]: none has come, the application or the user leaves it none, it
     * was let go, or it is the one that carries already.
     */
    fun attached(facts: StandbyFacts): StandbyNow =
        when (val now = slotFor(facts).now()) {
            is StandbyNow.Unattached -> now
            is StandbyNow.Attached -> if (link.takes(now.terms) == MayMove.No || now.isTheDefaults(facts)) StandbyNow.Unattached else now
        }

    private fun StandbyNow.Attached.isTheDefaults(facts: StandbyFacts): Boolean =
        network == facts.on && facts.cellular != RadioUse.Carries && facts.wifi != RadioUse.Carries

    /**
     * Gives back what is needed no more: a network let go once the protocol took that and has no socket on it; a claimed one once the default
     * network answers again and no socket is on it, at once when it may not be moved onto or the platform holds the app back, or at
     * [CLAIM_LIMIT] if it does not carry by then, whether no network came or it answers no better.
     */
    fun settle(facts: StandbyFacts): Settled {
        cellular.settle(facts.gaveUp, facts.cellular)
        wifi.settle(facts.gaveUp, facts.wifi)
        val first = relax(cellular, facts, facts.cellular)
        val second = relax(wifi, facts, facts.wifi)
        return if (first == Settled.GivenBack) first else second
    }

    private fun relax(
        slot: RadioSlot<*>,
        facts: StandbyFacts,
        use: RadioUse,
    ): Settled {
        val brief =
            when (val h = slot.holding) {
                is Holding.NotHeld, is Holding.Held, is Holding.Leaving -> return Settled.Unchanged
                is Holding.Brief -> h
            }
        if (use == RadioUse.Carries) {
            slot.carries(source.pace)
            return Settled.Unchanged
        }
        val now = clock.now()
        when (val path = facts.path) {
            is PathAnswers.InTime -> if (use == RadioUse.Beside) return Settled.Unchanged
            is PathAnswers.Stopped -> {
                // One that carried and is left again ends as the default route answers: the wait for a network is over.
                val expired = brief.worth == Worth.Unused && now.raw >= brief.until.raw
                val refused =
                    when (val attached = brief.hold.now()) {
                        is StandbyNow.Unattached -> false
                        is StandbyNow.Attached -> link.takes(attached.terms) == MayMove.No
                    }
                if (!expired && !refused && facts.route !is DefaultRoute.HeldBack) return Settled.Unchanged
                claims = Claims.GivenBack(path.stop)
            }
        }
        slot.needlessIfUnused(source.pace, now)
        when (use) {
            RadioUse.None -> slot.release()
            RadioUse.Beside, RadioUse.Carries -> slot.leaves(giveUp())
        }
        return Settled.GivenBack
    }

    /** Releases what is held: at the connection's end. */
    fun release() {
        val now = clock.now()
        for (slot in listOf(cellular, wifi)) {
            slot.needlessIfUnused(source.pace, now)
            slot.release()
        }
    }
}
