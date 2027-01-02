@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.Published
import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.ClientMigration
import com.ditchoom.quic.QuicMigration
import com.ditchoom.quic.QuicNetwork
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicStaysBecause
import com.ditchoom.quic.StandbyLinkChange
import com.ditchoom.quic.quiche.core.loop.SocketOwnership
import com.ditchoom.quic.quiche.core.path.FeedWake
import com.ditchoom.quic.quiche.core.path.Silence
import com.ditchoom.transport.network.StandbyGrant
import com.ditchoom.transport.network.StandbySource
import com.ditchoom.transport.network.grants
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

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
    /** No standby link can be held for it, [why]: a server, a socket of the caller's, a policy that never moves, a monitor that cannot tell, or none on this device. */
    class Shut(
        val why: QuicStaysBecause,
    ) : StandbyDoor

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
        is SocketOwnership.Lent -> StandbyDoor.Shut(QuicStaysBecause.CallersSocket)
        is SocketOwnership.Owned ->
            when (w.silence) {
                Silence.Off ->
                    StandbyDoor.Shut(
                        when (w.options.migration) {
                            is ClientMigration.Never -> QuicMigration.SwitchedOff
                            is ClientMigration.WhenPossible -> QuicStaysBecause.NoNetworkMonitor
                        },
                    )
                Silence.On ->
                    when (w.standby) {
                        is StandbySource.None -> StandbyDoor.Shut(QuicStaysBecause.NoStandbyLink)
                        is StandbySource.Claimable -> StandbyDoor.Open(StandbyAsks(wake, w.options.standbyLink), w.standby)
                    }
            }
    }

/** What a change to [link] answers on a connection that has not ended; main-safe, never blocking. */
internal fun StandbyDoor.change(link: StandbyLink): StandbyLinkChange =
    when (this) {
        is StandbyDoor.Shut -> answerOf(StandbySource.None.grants(link))
        is StandbyDoor.Open -> answerOf(source.grants(link)).also { if (it is StandbyLinkChange.Asked) asks.ask(link) }
    }

/** Whether the connection can change network: a door that is open and a handshake that settled [QuicMigration.Possible]; otherwise why not. */
internal fun StandbyDoor.networkOf(
    migration: QuicMigration,
    change: (StandbyLink) -> StandbyLinkChange,
): QuicNetwork =
    when (this) {
        is StandbyDoor.Shut -> QuicNetwork.Stays(why)
        is StandbyDoor.Open ->
            when (migration) {
                is QuicMigration.Possible -> QuicNetwork.Moves(change)
                is QuicMigration.CannotMove -> QuicNetwork.Stays(migration)
            }
    }

private fun answerOf(grant: StandbyGrant): StandbyLinkChange =
    if (grant == StandbyGrant.Granted) StandbyLinkChange.Asked else StandbyLinkChange.Refused(QuicRefusal.Platform.StandbyLinkNotHeld)
