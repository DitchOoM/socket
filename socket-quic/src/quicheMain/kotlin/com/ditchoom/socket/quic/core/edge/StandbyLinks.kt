@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.QuicRefusal
import com.ditchoom.socket.quic.StandbyLink
import com.ditchoom.socket.quic.StandbyLinkChange
import com.ditchoom.socket.quic.core.loop.SocketOwnership
import com.ditchoom.socket.quic.core.observe.Published
import com.ditchoom.socket.quic.core.path.FeedWake
import com.ditchoom.socket.quic.core.path.Silence
import com.ditchoom.socket.quic.core.udp.SocketPin
import kotlinx.coroutines.flow.Flow
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Where a client's standby link comes from on this runtime. */
internal sealed interface StandbySource {
    /** No standby link can be held here: [StandbyLink.KeepCellularReady] is answered [QuicRefusal.Platform.StandbyLinkNotHeld]. */
    data object None : StandbySource

    /**
     * A standby link can be held: [take] claims it until the claim is released; [standing] says whether the platform
     * refused it (a missing permission), which a connect and a change answer typed.
     */
    class Holdable(
        val standing: () -> Standing = { Standing.Grantable },
        val take: () -> StandbyHold,
    ) : StandbySource
}

/** Whether the platform grants a standby link when one is asked. */
internal sealed interface Standing {
    data object Grantable : Standing

    /** It refused the last request, for [refusal]. */
    class Refused(
        val refusal: QuicRefusal,
    ) : Standing
}

/** One connection's claim on the standby link: what it attaches now, each change on [changes], until [release]. */
internal interface StandbyHold {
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

    /** A network a socket can be pinned to, whatever the default route is. */
    class Attached(
        val pin: SocketPin.Network,
    ) : StandbyNow
}

/** The standby source of this runtime: Android's cellular standby; none elsewhere. */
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
        val source: StandbySource.Holdable,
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
                        is StandbySource.Holdable -> StandbyDoor.Open(StandbyAsks(wake, w.options.standbyLink), w.standby)
                    }
            }
    }

/** What a change to [link] answers on a connection that has not ended; main-safe, never blocking. */
internal fun StandbyDoor.change(link: StandbyLink): StandbyLinkChange =
    when (this) {
        is StandbyDoor.Shut ->
            when (link) {
                is StandbyLink.OnDemand -> StandbyLinkChange.Asked
                is StandbyLink.KeepCellularReady -> StandbyLinkChange.Refused(QuicRefusal.Platform.StandbyLinkNotHeld)
            }
        is StandbyDoor.Open ->
            when (link) {
                is StandbyLink.OnDemand -> StandbyLinkChange.Asked.also { asks.ask(link) }
                is StandbyLink.KeepCellularReady ->
                    when (val standing = source.standing()) {
                        is Standing.Refused -> StandbyLinkChange.Refused(standing.refusal)
                        is Standing.Grantable -> StandbyLinkChange.Asked.also { asks.ask(link) }
                    }
            }
    }
