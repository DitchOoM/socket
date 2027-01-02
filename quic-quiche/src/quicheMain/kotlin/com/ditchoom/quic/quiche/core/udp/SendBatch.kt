package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.loop.Confined
import com.ditchoom.quic.quiche.ReplySource
import com.ditchoom.quic.quiche.SendTarget

/**
 * The datagrams a pass has for the network, in order, in one contiguous block: slot `i` starts at
 * `i * maxDatagramSize`. Datagrams the network did not take stay for the next pass; a full batch stops the pass
 * from collecting more output, which is the back-pressure into quiche. One thread uses a batch at a time: the
 * loop, or the caller that holds the lane.
 *
 * A link reads the datagrams where quiche wrote them: the batch is its [SendRecords], for the [run] last begun.
 */
@Confined
internal class SendBatch(
    val storage: NativeBytes,
    val limits: BatchLimits,
    /** Which lane this batch is: 0 is the loop's, a caller's lane is its pool index plus one. */
    val lane: Int = 0,
) : SendRecords {
    private val lengths = IntArray(limits.maxDatagrams)
    private val targets = Array<SendTarget>(limits.maxDatagrams) { SendTarget.ConnectedPeer }
    private val sockets = IntArray(limits.maxDatagrams)
    private val written = LongArray(limits.maxDatagrams)
    private val offers = Array(limits.maxDatagrams) { Offer.First }
    private var committed = 0
    private var taken = 0

    /** The run a link is handed: [count] datagrams from the [first]th pending one on, those with no address of their own to [connectedTo]. */
    private var first = 0
    override var count = 0
        private set
    private var connectedTo: PeerKey = PeerKey.Unknown

    /** The size each of the run's datagrams is cut at: its group's first datagram's length. */
    private val segments = IntArray(limits.maxDatagrams)

    /** The first of the run's datagrams its link had no room for, or [count] when it had room for all, and what the link said. */
    var waitsFrom = 0
        private set
    var waitsFor: RecordOutcome = RecordOutcome.Sent
        private set

    /**
     * The last of the run's datagrams its peer refused, or [count] when it refused none, and why; one refused for an earlier datagram
     * ([answersAnEarlierOne]) before any other, as it can still leave.
     */
    var refusedAt = 0
        private set
    var refusal: DatagramRefusal.PeerRefusal = DatagramRefusal.PeerRefusal.NoSuchEnd
        private set

    val pending: Int get() = committed - taken

    fun room(): Room = if (committed == limits.maxDatagrams) Room.Full else Room.Open

    /** Where the next datagram is written, and how much it may hold. */
    fun nextOffset(): Int = committed * limits.maxDatagramSize

    /**
     * The next datagram, of [length] bytes and written at [writtenNanos] on the loop's clock, goes to [target] from the
     * socket [socket] names.
     */
    fun commit(
        length: Int,
        writtenNanos: Long,
        target: SendTarget,
        socket: SocketTicket = SocketTicket.FIRST,
    ) {
        lengths[committed] = length
        written[committed] = writtenNanos
        targets[committed] = target
        sockets[committed] = socket.value
        offers[committed] = Offer.First
        committed++
    }

    /** The [n]th datagram not yet taken. */
    fun offsetOf(n: Int): Int = (taken + n) * limits.maxDatagramSize

    fun lengthOf(n: Int): Int = lengths[taken + n]

    fun targetOf(n: Int): SendTarget = targets[taken + n]

    /** When the [n]th datagram not yet taken was written into the batch. */
    fun writtenOf(n: Int): Long = written[taken + n]

    /** The [n]th datagram not yet taken's last eight bytes, its AEAD tag, first byte highest; a shorter one's all. */
    fun tagOf(n: Int): Long {
        val end = offsetOf(n) + lengthOf(n)
        var tag = 0L
        for (at in maxOf(offsetOf(n), end - TAG_BYTES) until end) tag = (tag shl BYTE_BITS) or storage.byteAt(at).toLong()
        return tag
    }

    /** How often the oldest pending datagram was offered: each that is refused for an earlier one is offered [Offer.Again], once. */
    fun offer(): Offer = offers[taken]

    /** The oldest pending datagram stays, and its next offer is its last. */
    fun offerAgain() {
        offers[taken] = Offer.Again
    }

    /**
     * Of the run's first [done] datagrams, which the network is through with, the one at [refusedAt] did not leave and can: it takes the
     * place of the [done]th, whose bytes nobody needs any more, and is the one left. What is still told of a datagram that left (its length,
     * its tag, when it was written) goes to the free place.
     */
    fun keepRefused(done: Int) {
        val to = taken + first + done - 1
        val from = taken + first + refusedAt
        refusedAt = done - 1
        if (from == to) return
        val length = lengths[to]
        val at = written[to]
        val target = targets[to]
        val tag = if (length >= TAG_BYTES) storage.longAt(to * limits.maxDatagramSize + length - TAG_BYTES) else 0L
        storage.copyFrom(storage, from * limits.maxDatagramSize, to * limits.maxDatagramSize, lengths[from])
        lengths[to] = lengths[from]
        written[to] = written[from]
        targets[to] = targets[from]
        offers[to] = offers[from]
        lengths[from] = length
        written[from] = at
        targets[from] = target
        if (length >= TAG_BYTES) storage.putLong(from * limits.maxDatagramSize + length - TAG_BYTES, tag)
    }

    /**
     * The [from]th pending datagram takes the place of the [to]th, before it, which is gone: how the datagrams a batch still holds close up
     * once some between them left.
     */
    fun moveUp(
        from: Int,
        to: Int,
    ) {
        if (from == to) return
        storage.copyFrom(storage, offsetOf(from), offsetOf(to), lengthOf(from))
        lengths[taken + to] = lengths[taken + from]
        written[taken + to] = written[taken + from]
        targets[taken + to] = targets[taken + from]
        sockets[taken + to] = sockets[taken + from]
        offers[taken + to] = offers[taken + from]
    }

    /** Only the first [count] pending datagrams are left: those after them are gone. */
    fun keepFirst(count: Int) {
        committed = taken + count
        took(0)
    }

    /** The socket the [n]th datagram not yet taken leaves from. */
    fun socketOf(n: Int): SocketTicket = SocketTicket(sockets[taken + n])

    /** How many pending datagrams from the [n]th on leave from the same socket as it: one send call's worth. */
    fun runFrom(n: Int): Int {
        val socket = sockets[taken + n]
        var end = n + 1
        while (end < pending && sockets[taken + end] == socket) end++
        return end - n
    }

    /**
     * What one link send is handed: the datagrams from the [n]th pending one on that leave from the same socket as it, [most] at most, for a
     * link that cuts at most [perGroup] of them from one message (one, where it cuts none). A datagram for the connected peer names [peer]:
     * [PeerKey.Unknown] on a connected link.
     */
    fun run(
        n: Int,
        most: Int,
        perGroup: Int,
        peer: PeerKey,
    ): SendRecords {
        first = n
        count = minOf(runFrom(n), most)
        connectedTo = peer
        waitsFrom = count
        waitsFor = RecordOutcome.Sent
        refusedAt = count
        group(perGroup)
        return this
    }

    /**
     * Consecutive datagrams to one target form a group of at most [perGroup], all of one length but the last, which may be shorter and ends
     * the group, and a group's bytes stay within the kernel's limit.
     */
    private fun group(perGroup: Int) {
        var size = 0
        var members = 0
        var open = false
        for (i in 0 until count) {
            val length = length(i)
            val joins =
                open &&
                    members < perGroup &&
                    length <= size &&
                    (members + 1).toLong() * size <= GSO_MAX_BYTES &&
                    target(i) == target(i - 1) &&
                    source(i) == source(i - 1)
            if (joins) {
                members++
                open = length == size
            } else {
                size = length
                members = 1
                open = perGroup > 1
            }
            segments[i] = size
        }
    }

    override val memory: PlatformBuffer get() = storage.owner

    override fun offset(index: Int): Int = offsetOf(first + index)

    override fun length(index: Int): Int = lengthOf(first + index)

    override fun segmentSize(index: Int): Int = segments[index]

    override fun target(index: Int): PeerKey =
        when (val to = targetOf(first + index)) {
            is SendTarget.ConnectedPeer -> connectedTo
            is SendTarget.ServerReply -> to.to
        }

    /** The address a reply is to leave from, when quiche named one for it: the socket's own choice otherwise. */
    override fun source(index: Int): PeerKey =
        when (val to = targetOf(first + index)) {
            is SendTarget.ConnectedPeer -> PeerKey.Unknown
            is SendTarget.ServerReply ->
                when (val from = to.from) {
                    is ReplySource.Recorded -> from.key
                    is ReplySource.Undecodable -> PeerKey.Unknown
                }
        }

    override fun settle(
        index: Int,
        outcome: RecordOutcome,
    ) {
        when (outcome) {
            is RecordOutcome.Sent -> Unit
            is RecordOutcome.WouldBlock, is RecordOutcome.NoBuffers ->
                if (waitsFrom == count) {
                    waitsFrom = index
                    waitsFor = outcome
                }
            is RecordOutcome.Refused ->
                if (refusedAt == count || outcome.reason.answersAnEarlierOne() || !refusal.answersAnEarlierOne()) {
                    refusedAt = index
                    refusal = outcome.reason
                }
        }
    }

    /** The network took the first [count] pending datagrams. */
    fun took(count: Int) {
        taken += count
        if (taken == committed) {
            taken = 0
            committed = 0
        }
    }
}

/** Which offer of a datagram to the network comes next. */
internal enum class Offer { First, Again }

private const val TAG_BYTES = 8
private const val BYTE_BITS = 8

/** `QN_GSO_MAX_BYTES`: the most bytes one segmented message carries. */
private const val GSO_MAX_BYTES = 65_000
