@file:OptIn(ExperimentalSansIoApi::class)
@file:MustUseReturnValues

package com.ditchoom.io.datagram

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.jvm.JvmInline

/**
 * One datagram socket as a loop passes over it: the datagram counterpart of [com.ditchoom.io.ByteLink]. A `ByteLink` is
 * suspending and a driver calls it one call at a time; a `DatagramLink` never suspends and never blocks, and the loop
 * thread calls it once per wake: [send] what is ready, [receive] what waits, then sleep until [waits] says to wake.
 *
 * One thread uses a link at a time (the loop's, or the caller that holds its lane). A link's [capability] only steps
 * down: a kernel that refuses a batched call is answered by the next simpler one, and never the other way. So does
 * [maxPayload], within one [pathEpoch]: it rises only across an epoch.
 *
 * A peer that is gone is noticed by a timeout, which is the guarantee: the timer of the layer above the link, on every engine alike.
 * What the link hears of it earlier is a hint. A socket whose peer's host answered "port unreachable" may refuse a later send as
 * [DatagramRefusal.PeerRefusal.Unreachable.Port], and a platform may keep that answer to itself until its connection ends, so a layer that acts on
 * the hint only gives up sooner; it never relies on getting one.
 */
@EngineApi
interface DatagramLink {
    /**
     * What this link is, stated once when it opened: what it tells, what it obeys, how its socket reacts. Fixed for the life of the link.
     * The default, [LinkInfo.Nothing], is always true: it says nothing.
     */
    val info: LinkInfo get() = LinkInfo.Nothing

    /**
     * What one call of this link carries. Read each pass; it can only step down. The default, [LinkCapability.OneByOne], is always true:
     * a link that does not batch carries one datagram per call.
     */
    val capability: LinkCapability get() = LinkCapability.OneByOne

    /** What the loop waits on to learn this link has something to do. */
    val waits: LinkWaits

    /** How the loop learns that a send which would block can be tried again; see [RoomWake]. Fixed for the life of the link. */
    val roomWake: RoomWake get() = RoomWake.Poll

    /**
     * Why the link's sends wait, if they do: [SendWait.SocketFull] after a send ended on [RecordOutcome.WouldBlock] (the loop of a
     * link whose [roomWake] is [RoomWake.Signalled] watches for the socket to take writes while this holds), [SendWait.QueueFull]
     * after one ended on [RecordOutcome.NoBuffers] (the socket takes writes but the interface queue does not: the host asks again on
     * its own timer, because a write wait would fire at once and spin), else [SendWait.Open]. Ends when a send takes a record.
     * Read each pass.
     */
    val sendWait: SendWait get() = SendWait.Open

    /**
     * Which route the link's peers are reached over, as a number that changes when it may have changed: an ICE restart that
     * nominates another pair, a socket re-opened on another network. A link whose routes never change answers
     * [PathEpoch.First] for as long as it lives (the default). Read each pass, next to [maxPayload].
     */
    val pathEpoch: PathEpoch get() = PathEpoch.First

    /**
     * The most payload one datagram to [peer] carries now: the path's MTU where the platform knows it for that peer, else
     * the link's configured value. [PeerKey.Unknown] asks for the link-wide value. Read before building a datagram. Within
     * one [pathEpoch] it only steps down; a new epoch may raise it (a new route can carry more), and a reader that sees the
     * epoch change reads it again from the start.
     */
    fun maxPayload(peer: PeerKey): PayloadLimit

    /** Sends the datagrams of [records] in order, as many as the network takes this pass. Never blocks. */
    fun send(records: SendRecords): SendResult

    /** Receives what waits into [into]. Never blocks. */
    fun receive(into: ReceiveRecords): ReceiveResult

    /** Nothing more will be sent to or expected from [peer]: a link that keeps state per peer drops it. The default keeps nothing, so does nothing. */
    fun forget(peer: PeerKey) {}

    /** Closes the link: every socket it holds. */
    fun close(): LinkClosed
}

/** How many datagrams one call of a link carries, in each direction. */
@EngineApi
class LinkCapability(
    val send: SendBatching,
    val receive: ReceiveBatching,
) {
    @EngineApi
    companion object {
        /** One datagram per call, in both directions: what a link that does not batch carries. */
        val OneByOne: LinkCapability = LinkCapability(SendBatching.OneByOne, ReceiveBatching.OneByOne)
    }
}

/** How a link sends. */
@EngineApi
sealed interface SendBatching {
    /** One datagram per call. */
    data object OneByOne : SendBatching

    /** Several datagrams per call (`sendmmsg`, `sendmsg_x`), at most [maxDatagrams]. */
    class Multi(
        val maxDatagrams: Int,
    ) : SendBatching

    /** As [Multi], and one record may be several datagrams of one size cut by the kernel (`UDP_SEGMENT`), at most [maxSegments]. */
    class Segmented(
        val maxDatagrams: Int,
        val maxSegments: Int,
    ) : SendBatching
}

/** How a link receives. */
@EngineApi
sealed interface ReceiveBatching {
    /** One datagram per call. */
    data object OneByOne : ReceiveBatching

    /** Several datagrams per call (`recvmmsg`, `recvmsg_x`), at most [max]. */
    class Multi(
        val max: Int,
    ) : ReceiveBatching

    /** As [Multi], and the kernel joins datagrams of one size into one record (`UDP_GRO`). */
    class Coalesced(
        val max: Int,
    ) : ReceiveBatching
}

/** Why a link's sends wait now, and so what ends the wait. */
@EngineApi
enum class SendWait {
    /** Nothing waits: the last send took its records. */
    Open,

    /** The socket has no room: the wait ends when it takes writes again. A link of [RoomWake.Signalled] says when. */
    SocketFull,

    /**
     * The system has no buffer for the datagram (`ENOBUFS`: the interface queue is full) although the socket takes writes: a wait
     * for writability would end at once, so the wait ends on the loop's timer ([DatagramHost]'s blocked retry), whatever the link's [RoomWake].
     */
    QueueFull,
}

/** How a send that would block is tried again. */
@EngineApi
enum class RoomWake {
    /** The link says nothing when room appears: whoever drives it tries again on a timer. */
    Poll,

    /** The link's [DatagramLink.waits] fires when room appears (while [DatagramLink.sendWait] is [SendWait.SocketFull]): no timer is needed. */
    Signalled,
}

/** What wakes the loop for a link. It may grow: a system that waits another way adds a case, so whoever drives links itself keeps an `else`. */
@EngineApi
sealed interface LinkWaits {
    /** The loop waits on the link's descriptor [fd] becoming ready. */
    class Readiness(
        val fd: Int,
    ) : LinkWaits

    /**
     * The loop waits on the platform channel [channel] (a JDK `SelectableChannel`) with its own selector, for reads, and for
     * writes while [DatagramLink.sendWait] is [SendWait.SocketFull].
     */
    class Channel(
        val channel: ChannelWait,
    ) : LinkWaits

    /** The link's completion ring wakes the loop. */
    data object Completions : LinkWaits

    /** The platform calls back, and the link wakes the loop itself, through [wake]: the loop installs what waking it means. */
    class Callbacks(
        val wake: LoopWake,
    ) : LinkWaits
}

/**
 * The loop's side of a [LinkWaits.Callbacks] link. The link [fire]s it from whatever thread the platform calls back on, whenever the
 * callback has news for the loop (a datagram arrived, a send completed, the socket ended); the loop [install]s what waking it is,
 * once, before it first passes over the link. A fire before an install is lost, which costs nothing: a loop passes over a link when
 * it installs.
 */
@EngineApi
@OptIn(ExperimentalAtomicApi::class)
class LoopWake {
    private val target = AtomicReference<() -> Unit>(NOBODY)

    /** The loop: what firing does from now on. */
    fun install(wake: () -> Unit) {
        target.store(wake)
    }

    /** The link, on any thread: the loop has news to read. */
    fun fire() {
        target.load().invoke()
    }

    private companion object {
        val NOBODY: () -> Unit = {}
    }
}

/** How much payload one datagram carries: a byte count, or [Unknown] where neither the path nor the link says. */
@ExperimentalIoApi
@EngineApi
@JvmInline
value class PayloadLimit private constructor(
    @PublishedApi internal val raw: Int,
) {
    /** [known] with the limit when the path or the link reports one, [unknown] otherwise. Inline: neither lambda is allocated. */
    inline fun <R> fold(
        known: (ByteCount) -> R,
        unknown: () -> R,
    ): R = if (raw == UNKNOWN_RAW) unknown() else known(raw.bytes)

    override fun toString(): String = fold({ "PayloadLimit($it)" }, { "PayloadLimit.Unknown" })

    @EngineApi
    companion object {
        @PublishedApi
        internal const val UNKNOWN_RAW: Int = -1

        /** Neither the path nor the link reports a limit. */
        val Unknown: PayloadLimit = PayloadLimit(UNKNOWN_RAW)

        /** A limit of [bytes], which is at least one. */
        fun of(bytes: Int): PayloadLimit {
            require(bytes >= 1) { "a payload limit is at least one byte: $bytes" }
            return PayloadLimit(bytes)
        }
    }
}

/** What happened to one record of a send pass, written by the link into the caller's storage with [SendRecords.settle]. */
@EngineApi
sealed interface RecordOutcome {
    /** The network took the record. */
    data object Sent : RecordOutcome

    /** The socket had no room for the record now: it stays, and so does every record after it, for the next pass. */
    data object WouldBlock : RecordOutcome

    /**
     * The system had no buffer for the record now (`ENOBUFS`, a full interface queue): it stays, and so does every record after it,
     * as for [WouldBlock], but the socket still takes writes, so the retry is the loop's timer and not the socket's writability
     * ([DatagramLink.sendWait] says [SendWait.QueueFull]).
     *
     * A datagram to a group does not wait: it is consumed and gone, and the records after it go on. The full queue is the interface's it was to
     * leave by, and the groups on the other interfaces of the link, and its other peers, do not wait for that one (a VPN tunnel that is asleep can
     * refuse for minutes). The host counts it ([DatagramHost.datagramsDropped]).
     */
    data object NoBuffers : RecordOutcome

    /**
     * This peer will not take the record, for [reason]: the record is consumed (the caller does not retry it) and the
     * records for other peers go on. It is the only outcome that allocates, and it is made when a peer is refused.
     */
    class Refused(
        val reason: DatagramRefusal.PeerRefusal,
    ) : RecordOutcome
}

/**
 * The datagrams a pass has to send, in order, in one block of [memory]: record `i` is [length] bytes at [offset].
 * A pass settles each record it tries ([settle]); records it did not reach, and one that would block, stay for the next pass.
 */
@EngineApi
interface SendRecords {
    /** How many records are pending. */
    val count: Int

    val memory: PlatformBuffer

    fun offset(index: Int): Int

    fun length(index: Int): Int

    /** The size of each datagram of record [index] when the kernel cuts it, or its [length] when it is one datagram. */
    fun segmentSize(index: Int): Int

    /** Where record [index] goes, or [PeerKey.Unknown] on a connected link. */
    fun target(index: Int): PeerKey

    /** The local end record [index] leaves from, or [PeerKey.Unknown] where the kernel chooses. */
    fun source(index: Int): PeerKey

    /** What record [index] asks of the network besides its bytes: mark, hop limit, DSCP, fragmentation, interface. A link applies the ones it honours. */
    fun options(index: Int): SendOptions = SendOptions.Plain

    /**
     * The link says what became of record [index]. Records are settled in order, each at most once a pass, into storage the
     * caller owns and reuses, so a pass allocates nothing for [RecordOutcome.Sent], [RecordOutcome.WouldBlock] and [RecordOutcome.NoBuffers].
     */
    fun settle(
        index: Int,
        outcome: RecordOutcome,
    )
}

/**
 * The slots a pass receives into: the link fills them in order and says how many. Slot `i` is the [slotBytes] bytes of
 * [memory] that start at `i * slotBytes`; a datagram larger than a slot does not fit it, and the link drops it rather than
 * cut it. A link writes into [memory] at absolute offsets and leaves its position and limit alone.
 */
@EngineApi
interface ReceiveRecords {
    /** How many records the slots take. */
    val capacity: Int

    /** How many bytes each slot holds: the most payload one received datagram can have. */
    val slotBytes: Int

    val memory: PlatformBuffer

    /**
     * The link met a datagram larger than a slot and dropped it, without a record; its sender is given as in [from]. It counts toward what
     * the pass read (so a flood of them still ends a pass), and the receiver adds it to the count callers read (see
     * [DatagramInbox.truncatedCount]).
     */
    fun truncated(
        family: PeerFamily,
        port: Int,
        hi: Long,
        lo: Long,
        scope: Int,
    )

    /**
     * Slot [index] holds [length] bytes at [offset]. Resets the slot's facts below to unknown; the setters follow, [from] always.
     * Each fact has one setter, so a link says only what its platform tells and a new fact is a new setter, which breaks nobody.
     */
    fun fill(
        index: Int,
        offset: Int,
        length: Int,
    )

    /**
     * Who sent slot [index]'s datagram, as address bits (family, port, the two address words, scope): primitives, no object. A reader that
     * keeps a peer (the machine layer's host, with its few peers) makes a [PeerKey] from them; a protocol with an unbounded number of
     * peers reads the bits and makes none, so what a datagram costs does not depend on how many peers are live. Never [PeerFamily.Unknown].
     */
    fun from(
        index: Int,
        family: PeerFamily,
        port: Int,
        hi: Long,
        lo: Long,
        scope: Int,
    )

    /** The local end slot [index]'s datagram arrived on, where the link tells; bits as in [from]. */
    fun arrivedOn(
        index: Int,
        family: PeerFamily,
        port: Int,
        hi: Long,
        lo: Long,
        scope: Int,
    ) {}

    /** The multicast group (address and port) slot [index]'s datagram was sent to, where the link tells; bits as in [from]. */
    fun group(
        index: Int,
        family: PeerFamily,
        port: Int,
        hi: Long,
        lo: Long,
        scope: Int,
    ) {}

    /** The interface slot [index]'s datagram arrived on, where the link tells. */
    fun via(
        index: Int,
        via: Via,
    ) {}

    /** The ECN codepoint slot [index]'s datagram arrived with, where the link tells. */
    fun mark(
        index: Int,
        mark: Ecn,
    ) {}

    /** The TTL or hop limit slot [index]'s datagram arrived with, where the link tells. */
    fun hopLimit(
        index: Int,
        hops: HopLimit,
    ) {}
}

/** [ReceiveRecords.from] for a link that holds the sender as a key: the bits are the key's, no object is made. */
@InternalIoApi
fun ReceiveRecords.from(
    index: Int,
    peer: PeerKey,
) = from(index, peer.family, peer.port, peer.hi, peer.lo, peer.scope)

/** [ReceiveRecords.truncated] for a link that holds the sender as a key. */
@EngineApi
fun ReceiveRecords.truncated(from: PeerKey): Unit = truncated(from.family, from.port, from.hi, from.lo, from.scope)

/** [ReceiveRecords.arrivedOn] for a link that holds the local end as a key. */
@InternalIoApi
fun ReceiveRecords.arrivedOn(
    index: Int,
    end: PeerKey,
) = arrivedOn(index, end.family, end.port, end.hi, end.lo, end.scope)

/** [ReceiveRecords.group] for a link that holds the group as a key. */
internal fun ReceiveRecords.group(
    index: Int,
    group: PeerKey,
) = group(index, group.family, group.port, group.hi, group.lo, group.scope)

/** What a [DatagramLink.send] did. */
@EngineApi
sealed interface SendResult {
    /**
     * The first [count] records are consumed: each was settled [RecordOutcome.Sent] or [RecordOutcome.Refused], and the
     * caller drops them all. A record after them, settled [RecordOutcome.WouldBlock] or [RecordOutcome.NoBuffers] or not reached, stays. A refused
     * record never holds up the ones after it, so on an unconnected socket one dead peer blocks no other.
     */
    class Took(
        val count: Int,
    ) : SendResult

    /** The call itself was refused, for the whole socket and not for one peer: nothing was consumed, and [refusal] says why. */
    class Refused(
        val refusal: DatagramRefusal.PassRefusal,
    ) : SendResult
}

/** What a [DatagramLink.receive] did. */
@EngineApi
sealed interface ReceiveResult {
    /** [count] slots are filled. */
    class Got(
        val count: Int,
    ) : ReceiveResult

    /** Nothing waited. */
    data object Empty : ReceiveResult

    /** [count] slots are filled and more waits: call again without sleeping. */
    class Backlog(
        val count: Int,
    ) : ReceiveResult

    class Refused(
        val refusal: DatagramRefusal.PassRefusal,
    ) : ReceiveResult

    /**
     * The network answered a datagram this link sent to [peer] with a refusal ([why]: port unreachable, no route, too large): nothing is
     * filled by this call, and the link is as open as before. It is about that one peer only, and it is a hint: a host tells the
     * machine ([DatagramMachine.onPeerRefused]) and goes on reading; it never closes the link or touches another peer, and a late
     * or forged answer must not end anything by itself. Only a link whose socket raises the error to a read returns this (see
     * the engine's stated early refusal); one that keeps it to itself returns [Empty].
     */
    class PeerRefused(
        val peer: PeerKey,
        val why: DatagramRefusal.PeerRefusal,
    ) : ReceiveResult
}

/** What a [DatagramLink.close] did. */
@EngineApi
sealed interface LinkClosed {
    data object Closed : LinkClosed

    /** Closing failed after releasing what it could: [refusal] says why. */
    class Failed(
        val refusal: DatagramRefusal.LinkRefusal,
    ) : LinkClosed
}
