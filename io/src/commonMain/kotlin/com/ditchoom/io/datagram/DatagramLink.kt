package com.ditchoom.io.datagram

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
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
 * [DatagramRefusal.PortUnreachable], and a platform may keep that answer to itself until its connection ends, so a layer that acts on
 * the hint only gives up sooner; it never relies on getting one.
 */
@InternalIoApi
interface DatagramLink {
    /** What one call of this link carries. Read each pass; it can only step down. */
    val capability: LinkCapability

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

    /** Nothing more will be sent to or expected from [peer]: a link that keeps state per peer drops it; others do nothing. */
    fun forget(peer: PeerKey)

    /** Closes the link: every socket it holds. */
    fun close(): LinkClosed
}

/** How many datagrams one call of a link carries, in each direction. */
@InternalIoApi
class LinkCapability(
    val send: SendBatching,
    val receive: ReceiveBatching,
)

/** How a link sends. */
@InternalIoApi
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
@InternalIoApi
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
@InternalIoApi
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
@InternalIoApi
enum class RoomWake {
    /** The link says nothing when room appears: whoever drives it tries again on a timer. */
    Poll,

    /** The link's [DatagramLink.waits] fires when room appears (while [DatagramLink.sendWait] is [SendWait.SocketFull]): no timer is needed. */
    Signalled,
}

/** What wakes the loop for a link. */
@InternalIoApi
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
@InternalIoApi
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

/**
 * The explicit congestion notification bits of a datagram. [Unknown] is a receive-side answer only: the platform cannot
 * report the bits of this datagram, which is not the same as [NotEct] (the sender did not mark it). On a send a link
 * treats [Unknown] as [NotEct].
 */
@InternalIoApi
enum class EcnMark { NotEct, Ect1, Ect0, CongestionExperienced, Unknown }

/** How much payload one datagram carries: a byte count, or [Unknown] where neither the path nor the link says. */
@InternalIoApi
@JvmInline
value class PayloadLimit private constructor(
    private val raw: Int,
) {
    /** Whether a limit is known. */
    val isKnown: Boolean get() = raw != UNKNOWN_RAW

    /** The limit. @throws IllegalStateException when [isKnown] is false. */
    val bytes: ByteCount
        get() {
            check(isKnown) { "no payload limit is known" }
            return raw.bytes
        }

    @InternalIoApi
    companion object {
        private const val UNKNOWN_RAW = -1

        /** Neither the path nor the link reports a limit. */
        val Unknown: PayloadLimit = PayloadLimit(UNKNOWN_RAW)

        /** A limit of [bytes], which is at least one. */
        fun of(bytes: Int): PayloadLimit {
            require(bytes >= 1) { "a payload limit is at least one byte: $bytes" }
            return PayloadLimit(bytes)
        }
    }
}

/**
 * When a datagram arrived by the kernel's own stamp (`SO_TIMESTAMPNS`, `SO_TIMESTAMP`), as nanoseconds on the clock the
 * link converts it to, or [Absent] where the platform stamps nothing and the loop's reading of its pass is all there is.
 * Holds a bare `Long`, so a slot costs no object.
 */
@InternalIoApi
@JvmInline
value class KernelArrival private constructor(
    private val raw: Long,
) {
    /** Whether the kernel stamped the datagram. */
    val isStamped: Boolean get() = raw != ABSENT_RAW

    /** The stamp in nanoseconds. @throws IllegalStateException when [isStamped] is false. */
    val nanos: Long
        get() {
            check(isStamped) { "the kernel stamped no arrival time" }
            return raw
        }

    @InternalIoApi
    companion object {
        private const val ABSENT_RAW = Long.MIN_VALUE

        /** The platform stamped nothing. */
        val Absent: KernelArrival = KernelArrival(ABSENT_RAW)

        /** A stamp of [nanos], which is not negative. */
        fun of(nanos: Long): KernelArrival {
            require(nanos >= 0) { "an arrival stamp is not negative: $nanos" }
            return KernelArrival(nanos)
        }
    }
}

/**
 * The TTL or hop limit a datagram arrived with (RFC 791, RFC 8200), or [Absent] where the platform does not report it.
 * Holds a bare `Int`, so a slot costs no object.
 */
@InternalIoApi
@JvmInline
value class ArrivedHopLimit private constructor(
    private val raw: Int,
) {
    /** Whether the platform reported it. */
    val isReported: Boolean get() = raw != ABSENT_RAW

    /** The hop limit, 0 to 255. @throws IllegalStateException when [isReported] is false. */
    val value: Int
        get() {
            check(isReported) { "the platform reported no hop limit" }
            return raw
        }

    @InternalIoApi
    companion object {
        private const val ABSENT_RAW = -1

        /** The platform reported none. */
        val Absent: ArrivedHopLimit = ArrivedHopLimit(ABSENT_RAW)

        /** A reported limit; [value] is an octet. */
        fun of(value: Int): ArrivedHopLimit {
            require(value in 0..255) { "a hop limit is 0..255: $value" }
            return ArrivedHopLimit(value)
        }
    }
}

/** What happened to one record of a send pass, written by the link into the caller's storage with [SendRecords.settle]. */
@InternalIoApi
sealed interface RecordOutcome {
    /** The network took the record. */
    data object Sent : RecordOutcome

    /** The socket had no room for the record now: it stays, and so does every record after it, for the next pass. */
    data object WouldBlock : RecordOutcome

    /**
     * The system had no buffer for the record now (`ENOBUFS`, a full interface queue): it stays, and so does every record after it,
     * as for [WouldBlock], but the socket still takes writes, so the retry is the loop's timer and not the socket's writability
     * ([DatagramLink.sendWait] says [SendWait.QueueFull]).
     */
    data object NoBuffers : RecordOutcome

    /**
     * This peer will not take the record, for [reason]: the record is consumed (the caller does not retry it) and the
     * records for other peers go on. It is the only outcome that allocates, and it is made when a peer is refused.
     */
    class Refused(
        val reason: DatagramRefusal.PerPeer,
    ) : RecordOutcome
}

/**
 * The datagrams a pass has to send, in order, in one block of [memory]: record `i` is [length] bytes at [offset].
 * A pass settles each record it tries ([settle]); records it did not reach, and one that would block, stay for the next pass.
 */
@InternalIoApi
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

    fun mark(index: Int): EcnMark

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
@InternalIoApi
interface ReceiveRecords {
    /** How many records the slots take. */
    val capacity: Int

    /** How many bytes each slot holds: the most payload one received datagram can have. */
    val slotBytes: Int

    val memory: PlatformBuffer

    /**
     * The link met a datagram larger than a slot and dropped it, without a record: it counts toward what the pass read (so a
     * flood of them still ends a pass), and the receiver adds it to the count callers read (see [DatagramInbox.truncatedCount]).
     */
    fun truncated()

    /** Slot [index] holds [length] bytes at [offset], from [peer], that arrived on [arrivedOn] ([PeerKey.Unknown] where the link does not tell). */
    fun fill(
        index: Int,
        offset: Int,
        length: Int,
        peer: PeerKey,
        arrivedOn: PeerKey,
        mark: EcnMark,
        arrival: KernelArrival,
        hopLimit: ArrivedHopLimit,
    )
}

/** What a [DatagramLink.send] did. */
@InternalIoApi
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
        val refusal: DatagramRefusal,
    ) : SendResult
}

/** What a [DatagramLink.receive] did. */
@InternalIoApi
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
        val refusal: DatagramRefusal,
    ) : ReceiveResult
}

/** What a [DatagramLink.close] did. */
@InternalIoApi
sealed interface LinkClosed {
    data object Closed : LinkClosed

    /** Closing failed after releasing what it could: [refusal] says why. */
    class Failed(
        val refusal: DatagramRefusal,
    ) : LinkClosed
}
