@file:Suppress("ktlint:standard:filename") // rule Q names the deciding file path/Paths*: a client's own ids are judged here.

package com.ditchoom.quic.quiche.core.path

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.loop.Confined
import com.ditchoom.quic.quiche.LowestOwnId
import com.ditchoom.quic.quiche.MultipathId
import com.ditchoom.quic.quiche.OwnIdRoom
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.life.SpareId
import com.ditchoom.sansio.SystemEntropy

/** What the last push-out of a client's own ids came to, for the flight recording. */
internal enum class Push {
    /** Nothing was owed, or nothing could be asked without asking for the carrying path's id. */
    None,

    /** One id went out, with Retire Prior To past the lowest id a left path holds once at the peer's limit. */
    Pushed,

    /** One was owed, but quiche holds as many of our ids as it can until the peer retires what it was asked for. */
    AtCapacity,

    /** One was owed, and quiche refused the id. */
    Refused,
}

/** Whether a top-up may push an id out: not while a probe is open, whose path may hold the lowest id. */
internal enum class PushTurn { Allowed, Held }

/**
 * A client's own source connection ids. quiche issues none itself, so the peer is handed the spares it has room for,
 * and one more for each it retires ([replaceRetired]);
 * and once the peer holds none no path uses (RFC 9000 §5.1.1), one more is issued with retire_if_needed: below the
 * peer's `active_connection_id_limit` it is a spare, at it quiche raises Retire Prior To past the lowest id, a left
 * path's (§5.1.2). Every fact is read from quiche ([com.ditchoom.quic.quiche.QuicheApi.connOwnIds]); never pushed are
 * the carrying path's id, an id while a probe is open, or one past quiche's capacity.
 *
 * A probe the client abandoned may have had its id taken by the peer without an answer ever arriving here: each such
 * probe counts one id the peer may hold that quiche still shows unused, until a push makes up for it. Inside the
 * connection only.
 */
@Confined
internal class OwnIds(
    private val q: QuicheConnRef,
    private val issuer: IdIssuer,
    private val random: SystemEntropy,
    factory: BufferFactory,
) {
    private val retired = RetiredReader(factory)
    private var unseen = 0
    private var last = Push.None

    /** The datagrams the peer had sent here when [replaceRetired] last looked. */
    private var lookedAt = 0L

    /** The connection is established: the peer is given the spare ids a move needs. */
    fun established(): Issued = spares()

    /** Drains the ids the peer retired out of quiche, hands it the spares it has room for, and pushes one out when [turn] allows. */
    fun topUp(turn: PushTurn) {
        retired.read(q)
        spares()
        when (turn) {
            PushTurn.Allowed -> last = pushOut()
            PushTurn.Held -> Unit
        }
    }

    /**
     * Replaces the ids the peer retired with spares, once datagrams arrived since the last look ([arrived] in all): a
     * RETIRE_CONNECTION_ID comes in one, so a pass that heard nothing reads nothing.
     */
    fun replaceRetired(arrived: Long) {
        if (arrived == lookedAt) return
        lookedAt = arrived
        if (q.api.connRetiredScids(q.handle) > 0) topUp(PushTurn.Held)
    }

    /** The connection settled on a new path; the one it left keeps its id at the peer until pushed out. */
    fun landed() = topUp(PushTurn.Allowed)

    /** A probe was given up unanswered: the peer may hold the id it opened that path on. */
    fun abandoned() {
        unseen++
    }

    /** What the last push came to, once: [Push.None] after it is read. */
    fun took(): Push = last.also { last = Push.None }

    fun free() {
        retired.free()
        issuer.free()
    }

    private fun spares(): Issued {
        var issued = 0
        while (q.api.connScidsLeft(q.handle) > 0L) {
            when (issue(AtLimit.Refuse)) {
                is Taken.Seq -> issued++
                is Taken.Refused -> return Issued(issued)
            }
        }
        return Issued(issued)
    }

    private fun pushOut(): Push {
        val facts = q.api.connOwnIds(q.handle)
        if (facts.spares > unseen) return Push.None
        when (facts.lowest) {
            LowestOwnId.Unknown, LowestOwnId.Carrying -> return Push.None
            LowestOwnId.NotCarrying -> Unit
        }
        return when (facts.room) {
            OwnIdRoom.Full -> Push.AtCapacity
            OwnIdRoom.Open ->
                when (issue(AtLimit.PushOut)) {
                    is Taken.Seq -> Push.Pushed.also { if (unseen > 0) unseen-- }
                    is Taken.Refused -> Push.Refused
                }
        }
    }

    /** Gives the peer an id for [path], which is not the handshake's. */
    fun issueOn(path: MultipathId) {
        issuer.issueOn(q, path, drawn())
    }

    private fun issue(atLimit: AtLimit): Taken = issuer.issue(q, drawn(), atLimit)

    private fun drawn() = SpareId(random.nextLong(), random.nextLong(), random.nextLong(), random.nextLong())
}
