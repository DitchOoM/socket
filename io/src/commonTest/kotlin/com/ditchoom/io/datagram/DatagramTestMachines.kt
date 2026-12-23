@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put

/** A refusal the host told a machine: which peer, from which local end, why. */
internal class Refusal(
    val peer: PeerKey,
    val on: PeerKey,
    val why: DatagramRefusal,
)

/** What both test machines remember about what the host told them. */
internal abstract class Recording : DatagramMachine {
    val refusals = ArrayList<Refusal>()
    val lost = ArrayList<PeerKey>()

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ) {
        refusals += Refusal(peer, on, why)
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
    ) {
        lost += on
    }
}

/**
 * A STUN-like server: a request is eight bytes (a transaction id); the reply is the id, then the port and IPv4 address the
 * request came from (what XOR-MAPPED-ADDRESS reports, without the XOR), written from the end the request came to.
 */
internal class StunLikeServer : Recording() {
    private val peers = Array(CAPACITY) { PeerKey.Unknown }
    private val ons = Array(CAPACITY) { PeerKey.Unknown }
    private val ids = LongArray(CAPACITY)
    private var queued = 0
    var served = 0
        private set
    var lastOn: PeerKey = PeerKey.Unknown
        private set

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) {
        if (d.payload.remaining() != REQUEST || queued == CAPACITY || d.from.family != PeerFamily.V4) return
        ids[queued] = d.payload.readLong()
        peers[queued] = d.from
        ons[queued] = d.on
        queued++
    }

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        var sent = 0
        while (sent < queued) {
            val buffer = out.buffer(ons[sent])
            if (buffer.remaining() < REPLY) break
            buffer.writeLong(ids[sent])
            buffer.writeShort(peers[sent].port.toShort())
            buffer.writeInt(peers[sent].ipv4.toInt())
            if (out.cut(peers[sent]) == Put.Full) break
            served++
            lastOn = ons[sent]
            sent++
        }
        // What was not sent moves up; the machine keeps it for the next flush.
        for (i in sent until queued) {
            ids[i - sent] = ids[i]
            peers[i - sent] = peers[i]
            ons[i - sent] = ons[i]
        }
        queued -= sent
        return DatagramWake.Idle
    }

    companion object {
        const val REQUEST = 8
        const val REPLY = 14
        private const val CAPACITY = 64
    }
}

/**
 * A STUN-like client over several local ends: a request from each end to [server], retransmitted every [rtoNanos] up to
 * [maxSends] times, answered by matching the id and the end the reply came to.
 */
internal class StunLikeClient(
    private val locals: List<PeerKey>,
    private val server: PeerKey,
    private val rtoNanos: Long = 500_000_000L,
    private val maxSends: Int = 3,
) : Recording() {
    private val sentAt = LongArray(locals.size) { NEVER }
    val sends = IntArray(locals.size)

    /** The address the server saw each end as, or [PeerKey.Unknown] before an answer. */
    val mapped = Array(locals.size) { PeerKey.Unknown }
    val answeredAt = LongArray(locals.size) { NEVER }
    val failed = BooleanArray(locals.size)
    val repliesOn = ArrayList<PeerKey>()

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) {
        if (d.from != server || d.payload.remaining() != StunLikeServer.REPLY) return
        val id = d.payload.readLong()
        val i = (id - ID_BASE).toInt()
        if (i !in locals.indices || locals[i] != d.on || mapped[i] != PeerKey.Unknown) return
        mapped[i] = PeerKey.v4(d.payload.readShort().toInt() and 0xFFFF, d.payload.readInt().toUInt())
        answeredAt[i] = now.raw
        repliesOn += d.on
    }

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        var wake = DatagramWake.Idle
        for (i in locals.indices) {
            if (mapped[i] != PeerKey.Unknown || failed[i]) continue
            val due = if (sentAt[i] == NEVER) 0L else sentAt[i] + rtoNanos
            if (now.raw >= due) {
                if (sends[i] == maxSends) {
                    failed[i] = true
                    continue
                }
                val buffer = out.buffer(locals[i])
                if (buffer.remaining() >= StunLikeServer.REQUEST) {
                    buffer.writeLong(ID_BASE + i)
                    if (out.cut(server) == Put.Taken) {
                        sentAt[i] = now.raw
                        sends[i]++
                    }
                }
            }
            if (!failed[i] && sentAt[i] != NEVER) wake = wake.earlier(DatagramWake.at(Nanos(sentAt[i] + rtoNanos)))
        }
        return wake
    }

    companion object {
        private const val NEVER = -1L
        private const val ID_BASE = 0x5354554E00L
    }
}
