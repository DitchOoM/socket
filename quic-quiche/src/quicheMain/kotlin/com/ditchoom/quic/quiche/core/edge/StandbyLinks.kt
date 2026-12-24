@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.Published
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkUse
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.StandbyLink
import com.ditchoom.quic.StandbyLinkChange
import com.ditchoom.quic.quiche.core.loop.SocketOwnership
import com.ditchoom.quic.quiche.core.path.FeedWake
import com.ditchoom.quic.quiche.core.path.Silence
import com.ditchoom.quic.quiche.core.udp.SocketPin
import kotlinx.coroutines.flow.Flow
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Where a client's standby link comes from on this runtime. */
internal sealed interface StandbySource {
    /** No standby link can be held here: [StandbyLink.KeepCellularReady] is answered [QuicRefusal.Platform.StandbyLinkNotHeld]. */
    data object None : StandbySource

    /** Another radio's network can be claimed for a late answer or a silence, and given back; it cannot be kept ready. */
    interface Claimable : StandbySource {
        /** How often this process claims a radio for an answer that is only late. */
        val pace: ClaimPace

        /** What the user leaves of [radio]'s network, as far as it is known before one is claimed: Data Saver forbids cellular. */
        fun useAhead(radio: NetworkKind.Radio): RadioTerms

        /**
         * Claims the network of [radio] [beside] a default network that is no VPN, until the claim is released, or
         * [CLAIM_LIMIT_NANOS] passed without a network: a request of the platform's then ends by itself.
         */
        fun <R : NetworkKind.Radio> claim(
            beside: DefaultRoute.Bare,
            radio: R,
        ): StandbyHold<R>
    }

    /** Cellular can be kept ready too, for as long as the caller asks ([StandbyLink.KeepCellularReady]). */
    interface Holdable : Claimable {
        /** Whether the platform refused it (a missing permission), which a connect and a change answer typed. */
        fun standing(): Standing

        /** Keeps cellular ready [beside] a default network that is no VPN, until the hold is released. */
        fun keep(beside: DefaultRoute.Bare): StandbyHold<NetworkKind.Cellular>
    }
}

/** What is known of an app's use of a radio's network. */
internal sealed interface RadioTerms {
    /** The platform says: [use]. */
    class Said(
        val use: NetworkUse,
    ) : RadioTerms

    /** Nothing speaks against it, and whether it is roaming the platform does not say. */
    data object RoamingUnsaid : RadioTerms
}

/** Whether the platform grants a standby link when one is asked. */
internal sealed interface Standing {
    data object Grantable : Standing

    /** It refused the last request, for [refusal]. */
    class Refused(
        val refusal: QuicRefusal,
    ) : Standing
}

/** One connection's claim on the network of radio [R]: what it attaches now, each change on [changes], until [release]. */
internal interface StandbyHold<out R : NetworkKind.Radio> {
    /** What the standby link attaches now. */
    fun now(): StandbyNow

    /** Emits at each change of [now]. */
    val changes: Flow<StandbyNow>

    /** Releases the claim; the platform's request ends with the last claim. Called once. */
    fun release()
}

/** What a standby link attaches. */
internal sealed interface StandbyNow {
    data object Unattached : StandbyNow

    /** A network a socket can be pinned to, whatever the default route is, on what [terms] the app may use it. */
    class Attached(
        val pin: SocketPin.Network,
        val terms: RadioTerms,
    ) : StandbyNow
}

/** Whether a connection may move onto a network. */
internal enum class MayMove { Yes, No }

/**
 * Whether a connection asked to keep this link moves onto a network of [terms]: roaming too, unless the app says at home. A
 * network that may be roaming, for all the platform says, is not one at home.
 */
internal fun StandbyLink.takes(terms: RadioTerms): MayMove =
    when (terms) {
        is RadioTerms.Said -> takes(terms.use)
        is RadioTerms.RoamingUnsaid -> takes(NetworkUse.Roaming)
    }

private fun StandbyLink.takes(use: NetworkUse): MayMove =
    when (this) {
        is StandbyLink.DefaultLinkOnly -> MayMove.No
        is StandbyLink.KeepCellularReady, is StandbyLink.OnDemand ->
            when (use) {
                is NetworkUse.Home, is NetworkUse.Roaming -> MayMove.Yes
                is NetworkUse.Forbidden -> MayMove.No
            }
        is StandbyLink.OnDemandNotRoaming ->
            when (use) {
                is NetworkUse.Home -> MayMove.Yes
                is NetworkUse.Roaming, is NetworkUse.Forbidden -> MayMove.No
            }
    }

/** The standby source of this runtime: Android's radios, held or claimed; an iPhone's or iPad's, claimed; none elsewhere. */
internal expect val standbySourceOfThisRuntime: StandbySource

/** A change of a connection's standby link, numbered by [ticket]: the feed takes each ticket once, the latest only. */
internal class StandbyAsk(
    val ticket: Long,
    val link: StandbyLink,
)

/**
 * The standby link a client's connection is asked to keep, as the caller last asked: written from any thread, read by
 * the connection's network feed, which each write wakes. An ask never replaces a later one.
 */
@Published
internal class StandbyAsks(
    private val wake: FeedWake,
    first: StandbyLink,
) {
    private val latest = AtomicReference(StandbyAsk(FIRST_ASK, first))

    fun read(): StandbyAsk = latest.load()

    /** Asks for [link], numbered after the ask standing now; the feed takes it up at its next input. */
    fun ask(link: StandbyLink) {
        while (true) {
            val was = latest.load()
            if (latest.compareAndSet(was, StandbyAsk(was.ticket + 1, link))) break
        }
        wake.poke()
    }

    private companion object {
        /** The connect's own ask: the feed takes it first, as it has taken none before it. */
        const val FIRST_ASK = 1L
    }
}

/** Whether a connection's standby link can be changed while it runs. */
internal sealed interface StandbyDoor {
    /** No standby link can be held for it: a server, a lent socket, a policy that never moves, or none on this runtime. */
    data object Shut : StandbyDoor

    /** Its network feed takes each change from [asks], and holds the standby link from [source]. */
    class Open(
        val asks: StandbyAsks,
        val source: StandbySource.Claimable,
    ) : StandbyDoor
}

/**
 * A client's door: open only on its own socket ([ownership]), judging its path's silence (so moving on its own), with a
 * standby link to hold; its first ask is the connect's option, and each ask wakes the feed through [wake].
 */
internal fun standbyDoorOf(
    w: ClientWiring,
    ownership: SocketOwnership,
    wake: FeedWake,
): StandbyDoor =
    when (ownership) {
        is SocketOwnership.Lent -> StandbyDoor.Shut
        is SocketOwnership.Owned ->
            when (w.silence) {
                Silence.Off -> StandbyDoor.Shut
                Silence.On ->
                    when (w.standby) {
                        is StandbySource.None -> StandbyDoor.Shut
                        is StandbySource.Claimable -> StandbyDoor.Open(StandbyAsks(wake, w.options.standbyLink), w.standby)
                    }
            }
    }

/** What a change to [link] answers on a connection that has not ended; main-safe, never blocking. */
internal fun StandbyDoor.change(link: StandbyLink): StandbyLinkChange =
    when (this) {
        is StandbyDoor.Shut ->
            when (link) {
                is StandbyLink.OnDemand, is StandbyLink.OnDemandNotRoaming, is StandbyLink.DefaultLinkOnly -> StandbyLinkChange.Asked
                is StandbyLink.KeepCellularReady -> StandbyLinkChange.Refused(QuicRefusal.Platform.StandbyLinkNotHeld)
            }
        is StandbyDoor.Open ->
            when (link) {
                is StandbyLink.OnDemand, is StandbyLink.OnDemandNotRoaming, is StandbyLink.DefaultLinkOnly ->
                    StandbyLinkChange.Asked.also { asks.ask(link) }
                is StandbyLink.KeepCellularReady ->
                    when (source) {
                        is StandbySource.Holdable ->
                            when (val standing = source.standing()) {
                                is Standing.Refused -> StandbyLinkChange.Refused(standing.refusal)
                                is Standing.Grantable -> StandbyLinkChange.Asked.also { asks.ask(link) }
                            }
                        is StandbySource.Claimable -> StandbyLinkChange.Refused(QuicRefusal.Platform.StandbyLinkNotHeld)
                    }
            }
    }
