@file:Suppress("ktlint:standard:filename") // rule Q names the deciding file path/Paths*: a client's own ids are judged here.

package com.ditchoom.socket.quic.core.path

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.socket.quic.PeerTransportParams
import com.ditchoom.socket.quic.core.life.QuicheConnRef
import com.ditchoom.socket.quic.core.life.SpareId
import com.ditchoom.socket.quic.core.observe.Confined
import kotlin.random.Random

/**
 * A client's own source connection ids as quiche holds them, by sequence number, with the Retire Prior To quiche has
 * sent, kept as quiche's `cid.rs` keeps them; the handshake id is sequence 0. The peer takes the ids in the order they
 * were issued, one for each path it answers on: [taken] is the sequence the newest of those uses, [carrying] the one
 * the path the connection carries on uses. Every id below [taken] other than [carrying] belongs to a path the client
 * left, which the peer holds until it retires it.
 *
 * At the peer's `active_connection_id_limit` with no id of ours unused at the peer, a fresh id is issued with Retire
 * Prior To past the lowest such id (RFC 9000 §5.1.1, §5.1.2): without it a peer that keeps the paths a client left has
 * no id for the next one. Never past the id the carrying path or an open probe uses. Inside the connection only.
 */
@Confined
internal class OwnIds(
    private val q: QuicheConnRef,
    private val issuer: IdIssuer,
    private val random: Random,
    factory: BufferFactory,
) {
    private val retired = RetiredReader(factory)
    private var seqs = LongArray(INITIAL)
    private var c0s = LongArray(INITIAL)
    private var c1s = LongArray(INITIAL)

    /** Live ids, ascending; starts with the handshake id, whose bytes are not kept. */
    private var count = 1
    private var retirePriorTo = 0L
    private var taken = HANDSHAKE
    private var carrying = HANDSHAKE

    /** The connection is established: the peer is given the spare ids a move needs. */
    fun established(): Issued = spares()

    /** Reads out of quiche the ids the peer retired, hands it the spares it has room for, then pushes a left path's id out. */
    fun topUp() {
        for (id in retired.read(q)) retire(id.c0, id.c1)
        spares()
        pushOut()
    }

    /** The peer answered a probe of a new path: it did so on the lowest id of ours above the last it took. */
    fun validated() {
        for (i in 0 until count) {
            if (seqs[i] > taken) {
                taken = seqs[i]
                return
            }
        }
    }

    /** The connection settled on the path validated last; the one it left keeps its id at the peer until pushed out. */
    fun landed() {
        carrying = taken
        topUp()
    }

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

    /**
     * With no id of ours unused at the peer and a left path's id not yet asked for, quiche takes one more: below the
     * peer's limit it is a spare, at it quiche raises Retire Prior To past the lowest id not yet asked for, which is then
     * the left path's.
     */
    private fun pushOut() {
        if (count == 0 || seqs[count - 1] > taken) return
        val lowest = lowestUsable()
        if (lowest >= taken || lowest == carrying) return
        issue(AtLimit.PushOut)
    }

    private fun issue(atLimit: AtLimit): Taken {
        val id = SpareId(random.nextLong(), random.nextLong(), random.nextLong(), random.nextLong())
        val atPeerLimit = count.toLong() >= peerLimit()
        val result = issuer.issue(q, id, atLimit)
        when (result) {
            is Taken.Seq -> {
                if (atPeerLimit) retirePriorTo = lowestUsable() + 1
                add(result.seq, id.c0, id.c1)
            }
            is Taken.Refused -> Unit
        }
        return result
    }

    /** The limit quiche holds our ids to: the peer's, never below two (quiche's floor, and its limit until it is known). */
    private fun peerLimit(): Long =
        when (val params = q.api.connPeerTransportParams(q.handle)) {
            is PeerTransportParams.NotYetNegotiated -> MIN_LIMIT
            is PeerTransportParams.Negotiated -> maxOf(params.activeConnIdLimit, MIN_LIMIT)
        }

    private fun add(
        seq: Long,
        c0: Long,
        c1: Long,
    ) {
        if (count == seqs.size) {
            seqs = seqs.copyOf(count * 2)
            c0s = c0s.copyOf(count * 2)
            c1s = c1s.copyOf(count * 2)
        }
        seqs[count] = seq
        c0s[count] = c0
        c1s[count] = c1
        count++
    }

    /**
     * The peer retired the id of [c0] and [c1]; an id never issued here is the handshake id, which leads while it lives.
     * quiche's own move of Retire Prior To (`retire_scid`) leaves [lowestUsable] as it was.
     */
    private fun retire(
        c0: Long,
        c1: Long,
    ) {
        for (i in 0 until count) {
            if (seqs[i] != HANDSHAKE && c0s[i] == c0 && c1s[i] == c1) return removeAt(i)
        }
        if (count > 0 && seqs[0] == HANDSHAKE) removeAt(0)
    }

    private fun removeAt(index: Int) {
        seqs.copyInto(seqs, index, index + 1, count)
        c0s.copyInto(c0s, index, index + 1, count)
        c1s.copyInto(c1s, index, index + 1, count)
        count--
    }

    /** The lowest sequence at or above Retire Prior To; Retire Prior To itself when none is. */
    private fun lowestUsable(): Long {
        for (i in 0 until count) if (seqs[i] >= retirePriorTo) return seqs[i]
        return retirePriorTo
    }

    private companion object {
        const val INITIAL = 8
        const val HANDSHAKE = 0L
        const val MIN_LIMIT = 2L
    }
}
