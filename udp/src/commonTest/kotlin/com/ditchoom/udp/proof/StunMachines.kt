@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.udp.proof

import com.ditchoom.buffer.ReadBuffer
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
import com.ditchoom.sansio.Put
import kotlin.random.Random

/** Everything a datagram machine of the proof reads out of the host's lent window: a copy, since it is the machine's to keep. */
internal fun ReadBuffer.copyOut(): ByteArray = ByteArray(remaining()) { readByte() }

/** Writes [bytes] as one datagram from [from] to [to] through [out]; false when the host has no room, and nothing was sent. */
internal fun DatagramOutlet.sendBytes(
    from: PeerKey,
    to: PeerKey,
    bytes: ByteArray,
): Boolean {
    val room = buffer(from)
    if (room.remaining() < bytes.size) return false
    for (b in bytes) room.writeByte(b)
    return cut(to) == Put.Taken
}

internal const val MS = 1_000_000L

/** What happened to one STUN transaction. */
internal sealed interface StunResult {
    class Done(
        val server: PeerKey,
        val mapped: PeerKey,
        val at: Nanos,
    ) : StunResult

    class TimedOut(
        val server: PeerKey,
        val at: Nanos,
    ) : StunResult

    class Refused(
        val server: PeerKey,
        val why: DatagramRefusal,
        val at: Nanos,
    ) : StunResult
}

/**
 * Binding transactions from one local end, with the retransmission of RFC 8489 section 6.2.1: Rc = 7 requests, the
 * interval starting at RTO = 500 ms and doubling, then a last wait of Rm x RTO = 16 x 500 ms. Time is the `now` of each call.
 */
internal class StunClientMachine(
    private val local: PeerKey,
    private val random: Random,
) : DatagramMachine {
    private class Live(
        val server: PeerKey,
        val tx: TxId,
        val request: ByteArray,
    ) {
        var sent = 0
        var nextAt = 0L
    }

    private val live = ArrayList<Live>()
    val results = ArrayList<StunResult>()

    /** The `now` of every request the host took, in order. */
    val sentAt = ArrayList<Long>()

    fun bindingRequest(server: PeerKey): TxId {
        val tx = TxId(random.nextLong(), random.nextInt())
        live += Live(server, tx, MiniStun.encode(MiniStun.BINDING_REQUEST, tx, emptyList()))
        return tx
    }

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) {
        val message = MiniStun.decode(d.payload.copyOut()) ?: return
        if (message.type != MiniStun.BINDING_SUCCESS) return
        val transaction = live.firstOrNull { it.tx == message.tx } ?: return
        // RFC 8489 leaves "the answer came from the address asked" to the client; the link gives the source of every datagram.
        if (d.from != transaction.server) return
        val mapped = message.attributes[MiniStun.XOR_MAPPED_ADDRESS]?.let { MiniStun.parseXorMapped(it, message.tx) } ?: return
        results += StunResult.Done(transaction.server, mapped, now)
        live.remove(transaction)
    }

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ) {
        val refused = live.filter { it.server == peer }
        for (transaction in refused) results += StunResult.Refused(peer, why, now)
        live.removeAll(refused.toSet())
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
        val it = live.iterator()
        var wake = DatagramWake.Idle
        while (it.hasNext()) {
            val transaction = it.next()
            if (now.raw >= transaction.nextAt) {
                if (transaction.sent == REQUESTS) {
                    results += StunResult.TimedOut(transaction.server, now)
                    it.remove()
                    continue
                }
                if (!out.sendBytes(local, transaction.server, transaction.request)) continue
                sentAt += now.raw
                transaction.sent++
                val wait = if (transaction.sent == REQUESTS) FINAL_WAIT_MS else RTO_MS shl (transaction.sent - 1)
                transaction.nextAt = now.raw + wait * MS
            }
            wake = wake.earlier(DatagramWake.at(Nanos(transaction.nextAt)))
        }
        return wake
    }

    private companion object {
        const val REQUESTS = 7
        const val RTO_MS = 500L
        const val FINAL_WAIT_MS = 16 * RTO_MS
    }
}

/** A STUN server: answers each Binding request with the source address it saw (RFC 8489 section 6.3.1), from the end it came to. */
internal class StunServerMachine : DatagramMachine {
    private class Reply(
        val to: PeerKey,
        val from: PeerKey,
        val bytes: ByteArray,
    )

    private val replies = ArrayList<Reply>()
    var served = 0
        private set

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) {
        val message = MiniStun.decode(d.payload.copyOut()) ?: return
        if (message.type != MiniStun.BINDING_REQUEST) return
        val mapped = MiniStun.xorMapped(d.from, message.tx)
        replies += Reply(d.from, d.on, MiniStun.encode(MiniStun.BINDING_SUCCESS, message.tx, listOf(MiniStun.XOR_MAPPED_ADDRESS to mapped)))
        served++
    }

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ) = Unit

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
        while (replies.isNotEmpty()) {
            val reply = replies.first()
            if (!out.sendBytes(reply.from, reply.to, reply.bytes)) break
            replies.removeAt(0)
        }
        return DatagramWake.Idle
    }
}
