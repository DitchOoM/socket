package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.PeerKeys
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.io.loop.LoopOnly
import com.ditchoom.quic.quiche.isSameEnd
import com.ditchoom.quic.quiche.link.mustBeRead
import com.ditchoom.quic.quiche.link.mustFit

/** What a read left of the slots it was given. */
internal enum class ReadRoom {
    /** It read nothing at all. */
    Untouched,

    /** Some: the link had no more. */
    Left,

    /** None: more may wait. */
    Used,
}

/**
 * The datagrams of one read, where the link put them: a link fills a loop's one batch ([ReceiveRecords]), the loop hands each datagram on
 * from its slot and then [release]s them all. The batch is a block of equal slots, slot `i` at `i * maxDatagramSize`, and each slot's window
 * is made once, so a read hands quiche the very bytes the kernel wrote and allocates nothing.
 *
 * A loop's links share its batch: it reads one link at a time and delivers a read before it makes the next. quiche reads a datagram
 * synchronously, and a connection whose turn a caller holds copies it first, so the slots are free again at [release].
 */
@LoopOnly
internal class ReceiveBatch(
    private val block: NativeBytes,
    val limits: BatchLimits,
) : ReceiveRecords {
    init {
        limits.mustFit(block.capacity)
    }

    private val windows = Array(limits.maxDatagrams) { block.window(it * limits.maxDatagramSize, limits.maxDatagramSize) }

    /** The slot each record is in, and its length. */
    private val slots = IntArray(limits.maxDatagrams)
    private val lengths = IntArray(limits.maxDatagrams)

    // A datagram's two ends are kept as the bits the link gave; a key is made of them, from the reader's cache, only when asked.
    private val from = Ends(limits.maxDatagrams)
    private val to = Ends(limits.maxDatagrams)
    private var keys = PeerKeys(1)
    private var filled = 0
    private var cut = 0

    /** Datagrams read since [begin] or [release]: the whole ones and the ones cut. */
    private var read = 0

    override var capacity = limits.maxDatagrams
        private set
    override val slotBytes: Int get() = limits.maxDatagramSize
    override val memory: PlatformBuffer get() = block.owner

    val count: Int get() = filled

    /**
     * The next read is of a link that carries at most [most] datagrams a call and whose senders [keys] holds: a cache of the link's own, so
     * one link's many peers never cost another its few.
     */
    fun begin(
        most: Int,
        keys: PeerKeys,
    ): ReceiveBatch {
        mustBeRead(filled)
        capacity = most.coerceIn(1, limits.maxDatagrams)
        this.keys = keys
        read = 0
        return this
    }

    /** What the read since [begin] left of its room; a cut datagram took its share. */
    fun room(): ReadRoom =
        when {
            read == 0 -> ReadRoom.Untouched
            read < capacity -> ReadRoom.Left
            else -> ReadRoom.Used
        }

    /** The datagrams larger than a slot since the last call: dropped, never handed up. */
    fun takeTruncated(): Int = cut.also { cut = 0 }

    fun bytesAt(i: Int): NativeBytes = windows[slots[i]]

    fun lengthAt(i: Int): Int = lengths[i]

    fun fromAt(i: Int): PeerKey = from.keyOf(i, keys)

    /** The local address datagram [i] was sent to, or [PeerKey.Unknown] where its link does not tell: a socket bound to one address. */
    fun toAt(i: Int): PeerKey = to.keyOf(i, keys)

    /** Drops what came from any other end than [peer], as a connected socket's kernel would have. */
    fun keepOnly(peer: PeerKey) {
        var kept = 0
        for (i in 0 until filled) {
            if (!fromAt(i).isSameEnd(peer)) continue
            if (kept != i) {
                slots[kept] = slots[i]
                lengths[kept] = lengths[i]
                from.move(i, kept)
                to.move(i, kept)
            }
            kept++
        }
        filled = kept
    }

    /** The datagrams were delivered: their slots are free, and none is read afterwards. */
    fun release() {
        filled = 0
        read = 0
    }

    override fun truncated(
        family: PeerFamily,
        port: Int,
        hi: Long,
        lo: Long,
        scope: Int,
    ) {
        cut++
        read++
    }

    override fun fill(
        index: Int,
        offset: Int,
        length: Int,
    ) {
        if (index >= capacity) return
        slots[index] = offset / limits.maxDatagramSize
        lengths[index] = length
        to.clear(index)
        if (index >= filled) {
            read += index + 1 - filled
            filled = index + 1
        }
    }

    override fun from(
        index: Int,
        family: PeerFamily,
        port: Int,
        hi: Long,
        lo: Long,
        scope: Int,
    ) {
        if (index < capacity) from.set(index, family, port, hi, lo, scope)
    }

    override fun arrivedOn(
        index: Int,
        family: PeerFamily,
        port: Int,
        hi: Long,
        lo: Long,
        scope: Int,
    ) {
        if (index < capacity) to.set(index, family, port, hi, lo, scope)
    }
}

/** One end of each record of a batch, as address bits. */
private class Ends(
    size: Int,
) {
    private val families = Array(size) { PeerFamily.Unknown }
    private val ports = IntArray(size)
    private val his = LongArray(size)
    private val los = LongArray(size)
    private val scopes = IntArray(size)

    fun set(
        at: Int,
        family: PeerFamily,
        port: Int,
        hi: Long,
        lo: Long,
        scope: Int,
    ) {
        families[at] = family
        ports[at] = port
        his[at] = hi
        los[at] = lo
        scopes[at] = scope
    }

    fun clear(at: Int) {
        families[at] = PeerFamily.Unknown
    }

    fun move(
        at: Int,
        to: Int,
    ) = set(to, families[at], ports[at], his[at], los[at], scopes[at])

    fun keyOf(
        at: Int,
        keys: PeerKeys,
    ): PeerKey = keys.of(families[at], ports[at], his[at], los[at], scopes[at])
}

/** The sizes of a link's cache of the keys of the ends it hears. */
internal object HeardKeys {
    /** A socket connected to its one peer. */
    const val ONE = 1

    /** A socket that hears whoever writes to it. */
    const val MANY = 256
}

/** The address a reply to a datagram that arrived on [this] leaves from: that one, or the socket's [bound] address where its link did not tell. */
internal fun PeerKey.replyFrom(bound: PeerKey): PeerKey = if (family == PeerFamily.Unknown) bound else this
