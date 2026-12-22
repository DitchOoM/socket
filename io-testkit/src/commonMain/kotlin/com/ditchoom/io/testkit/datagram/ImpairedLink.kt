@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io.testkit.datagram

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramOutbox
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.LinkCapability
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkInfo
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PathEpoch
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos

/** What the network does to one datagram it took. */
sealed interface Fate {
    /** It is lost. */
    data object Lost : Fate

    /** It arrives [nanos] after it was sent. Two datagrams with different delays may arrive in either order. */
    @Value
    class After(
        val nanos: Long,
    ) : Fate

    /** It arrives twice, [first] and [second] nanoseconds after it was sent. */
    @Value
    class Twice(
        val first: Long,
        val second: Long,
    ) : Fate
}

/** Decides each datagram's [Fate]; [index] counts every datagram this link took, from 0. */
fun interface Impairment {
    fun of(
        index: Int,
        from: PeerKey,
        to: PeerKey,
        bytes: Int,
    ): Fate

    companion object {
        val Clean: Impairment = Impairment { _, _, _, _ -> Fate.After(0) }
    }
}

/**
 * A [DatagramLink] in front of one of socket's [VirtualDatagramLink]s that adds what the virtual net does not do: delivery in
 * another order than sending, and duplicates. Each datagram the host sends is held until its [Fate] says, then handed to the
 * virtual link at that time on the net's clock, so the virtual net's own loss rule, latency and route changes still apply.
 *
 * What it models of a route that gets smaller: a held datagram is checked against the inner link's limit when it is let go, and one that
 * is now too large is lost, either silently or with a refusal read by the sender's link, as [VirtualDatagramNet.tooLargeOnTheWay] says.
 * Datagrams already inside the net are left alone.
 *
 * The driver calls [release] before it turns the hosts and asks [nextRelease] for the next wake ([run] does both).
 */
class ImpairedLink(
    private val net: VirtualDatagramNet,
    val inner: VirtualDatagramLink,
    private val factory: BufferFactory,
    var impairment: Impairment = Impairment.Clean,
) : DatagramLink {
    private class Held(
        val due: Long,
        val order: Int,
        val to: PeerKey,
        val from: PeerKey,
        val bytes: ByteArray, // test code: a copy per held datagram is fine
    )

    private val held = ArrayList<Held>()
    private val outbox = DatagramOutbox(inner, factory, 64, 1500)
    private var taken = 0
    private var arrivalOrder = 0

    /** Datagrams the host handed to this link. */
    val sent: Int get() = taken

    override val info: LinkInfo get() = inner.info
    override val capability: LinkCapability get() = inner.capability
    override val waits: LinkWaits get() = inner.waits
    override val pathEpoch: PathEpoch get() = inner.pathEpoch

    override fun maxPayload(peer: PeerKey): PayloadLimit = inner.maxPayload(peer)

    override fun send(records: SendRecords): SendResult {
        for (i in 0 until records.count) {
            val length = records.length(i)
            if (length > inner.mtu) {
                records.settle(i, RecordOutcome.Refused(DatagramRefusal.PeerRefusal.TooLarge.Over(inner.mtu.bytes)))
                continue
            }
            val to = records.target(i)
            val from = records.source(i).let { if (it.family == PeerFamily.Unknown) inner.local else it }
            val memory = records.memory
            val offset = records.offset(i)
            val savedPosition = memory.position()
            val savedLimit = memory.limit()
            memory.setLimit(memory.capacity)
            memory.position(offset)
            memory.setLimit(offset + length)
            val bytes = memory.readByteArray(length)
            memory.setLimit(memory.capacity)
            memory.setLimit(savedLimit)
            memory.position(savedPosition)
            val index = taken++
            when (val fate = impairment.of(index, from, to, length)) {
                Fate.Lost -> Unit
                is Fate.After -> hold(net.now.raw + fate.nanos, to, from, bytes)
                is Fate.Twice -> {
                    hold(net.now.raw + fate.first, to, from, bytes)
                    hold(net.now.raw + fate.second, to, from, bytes.copyOf())
                }
            }
            records.settle(i, RecordOutcome.Sent)
        }
        return SendResult.Took(records.count)
    }

    private fun hold(
        due: Long,
        to: PeerKey,
        from: PeerKey,
        bytes: ByteArray,
    ) {
        held += Held(due, arrivalOrder++, to, from, bytes)
    }

    /** Hands every held datagram that is due at [now] to the virtual link, in due order. */
    fun release(now: Nanos) {
        if (held.isEmpty()) return
        val due = held.filter { it.due <= now.raw }.sortedWith(compareBy({ it.due }, { it.order }))
        if (due.isEmpty()) return
        held.removeAll(due.toSet())
        for (h in due) {
            if (h.bytes.size > inner.mtu) {
                when (net.tooLargeOnTheWay) {
                    TooLargeOnTheWay.BlackHole -> Unit
                    TooLargeOnTheWay.Refuse -> inner.refusePeer(h.to, DatagramRefusal.PeerRefusal.TooLarge.Over(inner.mtu.bytes))
                }
                continue
            }
            val view = factory.wrap(h.bytes)
            outbox.put(h.to, h.from, view)
            val took =
                when (val sent = inner.send(outbox)) {
                    is SendResult.Took -> sent.count
                    is SendResult.Refused -> 0
                }
            outbox.consume(took)
        }
    }

    /** When the earliest held datagram is due. */
    fun nextRelease(): DatagramWake = held.minOfOrNull { it.due }?.let { DatagramWake.at(Nanos(it)) } ?: DatagramWake.Idle

    override fun receive(into: ReceiveRecords): ReceiveResult = inner.receive(into)

    override fun forget(peer: PeerKey) = inner.forget(peer)

    override fun close(): LinkClosed = inner.close()
}
