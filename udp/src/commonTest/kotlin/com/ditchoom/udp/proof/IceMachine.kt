@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.udp.proof

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import kotlin.random.Random

/** One candidate pair of the proof's ICE: a local socket (the end the link is hosted under) and a remote address. */
internal class CandidatePair(
    val local: PeerKey,
    val remote: PeerKey,
    val priority: Int,
) {
    var state: CheckState = CheckState.Waiting
    var tx: TxId? = null
    var sent = 0
    var nextAt = 0L
    var nominating = false
    var useCandidateSeen = false

    override fun toString() = "$local -> $remote $state"
}

internal enum class CheckState { Waiting, InProgress, Succeeded, Failed }

/**
 * One ICE agent (RFC 8445, the connectivity-check core of it) as ONE [DatagramMachine] over SEVERAL local sockets: every
 * datagram names the local end it came to (`on`) and every one it writes names the end it leaves from, so the agent needs no
 * fan-out of its own. Pairs are every local end with every remote address of its family; each is checked at once (no pacing),
 * a request is answered with a binding response carrying the address it came from, and a response only counts when it came from the address the
 * request went to, to the end it left from (RFC 8445 section 7.2.5.2.1). The controlling agent nominates the first pair that
 * succeeds, with USE-CANDIDATE; the controlled agent accepts that pair. Credentials are plain strings, with no integrity.
 */
internal class IceMachine(
    private val controlling: Boolean,
    locals: List<PeerKey>,
    remotes: List<PeerKey>,
    private val localUfrag: String,
    private val remoteUfrag: String,
    private val random: Random,
) : DatagramMachine {
    val pairs: List<CandidatePair> =
        locals
            .flatMap { local -> remotes.filter { it.family == local.family }.map { local to it } }
            .mapIndexed { index, (local, remote) -> CandidatePair(local, remote, 1000 - index) }

    private val tieBreaker = random.nextLong()

    private class Owed(
        val from: PeerKey,
        val to: PeerKey,
        val bytes: ByteArray,
    )

    private val owed = ArrayList<Owed>()

    /** The pair both agents settle on, once there is one. */
    var nominated: CandidatePair? = null
        private set

    /** Every datagram heard: the local end it came to, and its source. */
    val heard = ArrayList<Pair<PeerKey, PeerKey>>()

    /** Refusals the host told, as (the remote, why). */
    val refused = ArrayList<Pair<PeerKey, DatagramRefusal>>()

    val isConnected: Boolean get() = nominated != null

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) {
        val message = MiniStun.decode(d.payload.copyOut()) ?: return
        heard += d.on to d.from
        val pair = pairs.firstOrNull { it.local == d.on && it.remote == d.from } ?: return
        when (message.type) {
            MiniStun.BINDING_REQUEST -> onRequest(pair, message)
            MiniStun.BINDING_SUCCESS -> onResponse(pair, message, now)
        }
    }

    private fun onRequest(
        pair: CandidatePair,
        message: StunMsg,
    ) {
        // The username names the receiver first: "<our ufrag>:<theirs>".
        if (message.attributes[MiniStun.USERNAME]?.decodeToString() != "$localUfrag:$remoteUfrag") return
        val mapped = MiniStun.xorMapped(pair.remote, message.tx)
        owed +=
            Owed(
                pair.local,
                pair.remote,
                MiniStun.encode(MiniStun.BINDING_SUCCESS, message.tx, listOf(MiniStun.XOR_MAPPED_ADDRESS to mapped)),
            )
        if (!controlling && MiniStun.USE_CANDIDATE in message.attributes) {
            pair.useCandidateSeen = true
            settleControlled(pair)
        }
    }

    private fun onResponse(
        pair: CandidatePair,
        message: StunMsg,
        now: Nanos,
    ) {
        if (pair.tx != message.tx || pair.state != CheckState.InProgress) return
        // Symmetric: the response must come from the address asked, to the end the request left from; onDatagram matched the pair by both.
        val wasNominating = pair.nominating
        pair.state = CheckState.Succeeded
        pair.tx = null
        if (controlling) {
            if (wasNominating) {
                nominated = pair
            } else if (pairs.none { it.nominating }) {
                pair.nominating = true
                pair.state = CheckState.Waiting
                pair.sent = 0
                pair.nextAt = now.raw
            }
        } else {
            settleControlled(pair)
        }
    }

    private fun settleControlled(pair: CandidatePair) {
        if (pair.useCandidateSeen && pair.state == CheckState.Succeeded && nominated == null) nominated = pair
    }

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ) {
        refused += peer to why
    }

    override fun onReady(
        peer: PeerKey,
        on: PeerKey,
        info: LinkInfo,
        now: Nanos,
    ) = Unit

    override fun onCut(
        from: PeerKey,
        on: PeerKey,
        now: Nanos,
    ) = Unit

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal.LinkRefusal,
        now: Nanos,
    ) = Unit

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        while (owed.isNotEmpty()) {
            val reply = owed.first()
            if (!out.sendBytes(reply.from, reply.to, reply.bytes)) break
            owed.removeAt(0)
        }
        var wake = DatagramWake.Idle
        if (nominated != null) return wake
        for (pair in pairs) {
            if (pair.state == CheckState.Succeeded && !pair.nominating) continue
            if (pair.state == CheckState.Failed) continue
            if (now.raw >= pair.nextAt) {
                if (pair.sent == REQUESTS) {
                    pair.state = CheckState.Failed
                    continue
                }
                val tx = pair.tx ?: TxId(random.nextLong(), random.nextInt()).also { pair.tx = it }
                if (!out.sendBytes(pair.local, pair.remote, request(pair, tx))) continue
                pair.state = CheckState.InProgress
                pair.sent++
                val wait = if (pair.sent == REQUESTS) FINAL_WAIT_MS else RTO_MS shl (pair.sent - 1)
                pair.nextAt = now.raw + wait * MS
            }
            wake = wake.earlier(DatagramWake.at(Nanos(pair.nextAt)))
        }
        return wake
    }

    private fun request(
        pair: CandidatePair,
        tx: TxId,
    ): ByteArray {
        val attributes = ArrayList<Pair<Int, ByteArray>>()
        attributes += MiniStun.USERNAME to MiniStun.text("$remoteUfrag:$localUfrag")
        attributes += MiniStun.PRIORITY to MiniStun.u32(pair.priority)
        attributes += (if (controlling) MiniStun.ICE_CONTROLLING else MiniStun.ICE_CONTROLLED) to MiniStun.u64(tieBreaker)
        if (pair.nominating) attributes += MiniStun.USE_CANDIDATE to ByteArray(0)
        return MiniStun.encode(MiniStun.BINDING_REQUEST, tx, attributes)
    }

    private companion object {
        const val REQUESTS = 7
        const val RTO_MS = 500L
        const val FINAL_WAIT_MS = 16 * RTO_MS
    }
}
