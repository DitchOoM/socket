@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.buffer.ByteCount
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LateLoopFact
import com.ditchoom.io.LoopWaitedOn
import com.ditchoom.sansio.Described
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Layer
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Where
import kotlin.time.Duration

// What a datagram link tells its observer, as the other layers tell theirs: one sealed type, one Layer that names it, and a typed
// fact each. A fact never holds payload bytes; an address is shown as the TCP layer shows a resolved one. A fact that depends on
// state of the link (a send that stops waiting) is made by the host from what it saw change, so every engine tells the same facts.

/** What a datagram link tells. Sealed: an app's `when` over it is exhaustive. */
@InternalIoApi
sealed interface DatagramObserved : Observed

/** The layer of a datagram link's facts: `config.observe(DatagramLayer.Info, logger)` tells opens, closes, waits and refusals; `DatagramLayer.Debug` also each batch each way. */
@InternalIoApi
object DatagramLayer : Layer<DatagramObserved>("Datagram", { it is DatagramObserved })

/** The totals of one link's life: datagrams and the bytes of the datagrams that went each way, those a peer refused, and those cut for being larger than a slot. */
@InternalIoApi
class DatagramTotals(
    val datagramsIn: Long,
    val datagramsOut: Long,
    val bytesIn: ByteCount,
    val bytesOut: ByteCount,
    val refused: Long,
    val truncated: Long,
) {
    override fun toString(): String = "in=$datagramsIn ($bytesIn), out=$datagramsOut ($bytesOut), refused=$refused, truncated=$truncated"
}

/** Why a hosted link ended. */
@InternalIoApi
sealed interface Closing {
    /** Its host removed it or was closed. */
    data object ByHost : Closing

    /** The link refused a call for the whole socket (or was closed under the host) with [why]: the machine was told it was lost. */
    class Refused(
        val why: DatagramRefusal.LinkRefusal,
    ) : Closing
}

/** The socket was opened as [local]: the system [granted] these buffers and the link batches as [send] and [receive] say. Told once, at open. */
@InternalIoApi
class LinkOpened
    @InternalIoApi
    constructor(
        val local: PeerKey,
        val granted: GrantedSocketBuffers,
        val send: SendBatching,
        val receive: ReceiveBatching,
        override val at: Where.Link,
    ) : Fact(),
        DatagramObserved {
        override val level: Level get() = Level.Info

        override fun write(out: FactWriter) {
            out.put("local", local.shown())
            when (granted) {
                is GrantedSocketBuffers.Granted -> {
                    out.put("sendBuffer", granted.send)
                    out.put("receiveBuffer", granted.receive)
                }
                GrantedSocketBuffers.NotReported -> out.put("buffers", Shown("NotReported"))
            }
            out.put("send", Shown(send.shown()))
            out.put("receive", Shown(receive.shown()))
        }
    }

/** No socket was opened for [local]: [why]. The link never existed; a bind that is refused because the address is in use is usually what a probe wants to know. */
@InternalIoApi
class LinkBindRefused
    @InternalIoApi
    constructor(
        val local: PeerKey,
        val why: DatagramRefusal,
        override val at: Where.Link,
    ) : Fact(),
        DatagramObserved {
        override val level: Level get() = Level.Warning

        override fun write(out: FactWriter) {
            out.put("local", local.shown())
            out.put("why", Shown(why.shown()))
        }
    }

/** An address a connected socket was to be opened to was not allowed, so it was not dialled: [why] names it and the reason. */
@InternalIoApi
class LinkDialRefused
    @InternalIoApi
    constructor(
        val why: Described,
        override val at: Where.Link,
    ) : Fact(),
        DatagramObserved {
        override val level: Level get() = Level.Warning

        override fun write(out: FactWriter) = why.describe(out)
    }

/**
 * The engine asked for could not be made, so links open on [using] instead: [wanted] is the engine the owner's platform has, and [why]
 * says what is missing (for natives, the artifact to add). Told by the engine that fell back, once, not at every open.
 */
@InternalIoApi
class EngineFellBack
    @InternalIoApi
    constructor(
        val wanted: String,
        val using: String,
        val why: String,
        override val at: Where.Link,
    ) : Fact(),
        DatagramObserved {
        override val level: Level get() = Level.Warning

        override fun write(out: FactWriter) {
            out.put("wanted", Shown(wanted))
            out.put("using", Shown(using))
            out.put("why", Shown(why))
        }
    }

/**
 * The link ended after [lifetime] (as the host's turns saw it) with [totals]. [Level.Info] when its host ended it, [Level.Problem]
 * when the socket refused a call for good, [Level.Warning] when the refusal was that it was closed under the host.
 */
@InternalIoApi
class LinkEnded
    @InternalIoApi
    constructor(
        val closing: Closing,
        val totals: DatagramTotals,
        val lifetime: Duration,
        override val at: Where.Link,
    ) : Fact(),
        DatagramObserved {
        override val level: Level
            get() =
                when (closing) {
                    Closing.ByHost -> Level.Info
                    is Closing.Refused -> if (closing.why === DatagramRefusal.LinkRefusal.Closed) Level.Warning else Level.Problem
                }

        override fun write(out: FactWriter) {
            when (closing) {
                Closing.ByHost -> out.put("closing", Shown("ByHost"))
                is Closing.Refused -> out.put("closing", Shown("Refused(${closing.why.shown()})"))
            }
            out.put("lifetime", lifetime)
            out.put("datagramsIn", totals.datagramsIn)
            out.put("datagramsOut", totals.datagramsOut)
            out.put("bytesIn", totals.bytesIn)
            out.put("bytesOut", totals.bytesOut)
            out.put("refused", totals.refused)
            out.put("truncated", totals.truncated)
        }
    }

/**
 * The link's sends began to wait, [by] a socket with no room ([Level.Info]) or a system queue with no buffer ([Level.Warning]:
 * the network is short of memory, and the host asks again on its timer).
 */
@InternalIoApi
class SendBlocked
    @InternalIoApi
    constructor(
        val by: SendWait,
        override val at: Where.Link,
    ) : Fact(),
        DatagramObserved {
        override val level: Level get() = if (by == SendWait.QueueFull) Level.Warning else Level.Info

        override fun write(out: FactWriter) = out.put("by", Shown(by.toString()))
    }

/** The link's sends, which waited [by] for [after], took records again; [retries] turns asked meanwhile. */
internal class SendUnblocked
    @InternalIoApi
    constructor(
        val by: SendWait,
        val after: Duration,
        val retries: Long,
        override val at: Where.Link,
    ) : Fact(),
        DatagramObserved {
        override val level: Level get() = Level.Info

        override fun write(out: FactWriter) {
            out.put("by", Shown(by.toString()))
            out.put("after", after)
            out.put("retries", retries)
        }
    }

/** A run of dropped datagrams to groups on one interface. */
internal sealed interface GroupDrops {
    /** The first of a run was dropped. */
    data object Began : GroupDrops

    /** The interface took a datagram again, or the link ended: [count] were dropped in a row. */
    class Ended(
        val count: Long,
    ) : GroupDrops {
        override fun toString(): String = "Ended($count)"
    }
}

/**
 * The interface [via] had no buffer for datagrams to groups, which are dropped ([RecordOutcome.NoBuffers]): told once when a run of them begins and once
 * when it is over, with how many they were. The machine is not told.
 */
internal class GroupDatagramsDropped
    @InternalIoApi
    constructor(
        val via: Via,
        val drops: GroupDrops,
        override val at: Where.Link,
    ) : Fact(),
        DatagramObserved {
        override val level: Level get() = Level.Info

        override fun write(out: FactWriter) {
            out.put("via", Shown(via.toString()))
            out.put("drops", Shown(drops.toString()))
        }
    }

/**
 * A datagram for [peer] was refused for [why] and dropped; the machine was told. [again] says an earlier refusal of this kind was told on
 * this link: the first of a kind is a [Level.Warning] (data was lost), the ones after it [Level.Debug], so a dead peer is not a fact per datagram.
 */
internal class PeerRefused
    @InternalIoApi
    constructor(
        val peer: PeerKey,
        val why: DatagramRefusal.PeerRefusal,
        val again: Boolean,
        override val at: Where.Link,
    ) : Fact(),
        DatagramObserved {
        override val level: Level get() = if (again) Level.Debug else Level.Warning

        override fun write(out: FactWriter) {
            out.put("peer", peer.shown())
            out.put("why", Shown(why.shown()))
            out.put("again", Shown(again.toString()))
        }
    }

/** The route the link's peers are reached over may have changed (a socket re-opened on another network): the link is in [epoch] now, and what was learned of the path starts again. */
internal class PathEpochChanged
    @InternalIoApi
    constructor(
        val epoch: PathEpoch,
        override val at: Where.Link,
    ) : Fact(),
        DatagramObserved {
        override val level: Level get() = Level.Info

        override fun write(out: FactWriter) = out.put("epoch", Shown(epoch.toString()))
    }

/**
 * The host of a datagram link was turned [late] after the time its machine asked to be turned at, over [bound]: the loop that
 * drives it was held, or not run, for that long. Every live link of the host is told the same at the same moment, so one stall
 * reads as one. Told by the host on its own turn, only when it is late.
 */
@ConsistentCopyVisibility
internal data class DatagramLoopLate
    @InternalIoApi
    constructor(
        override val late: Duration,
        override val bound: Duration,
        override val at: Where.Link,
    ) : Fact(),
        DatagramObserved,
        LateLoopFact {
        override val level: Level get() = Level.Warning
        override val waitedOn: LoopWaitedOn get() = LoopWaitedOn.Deadline

        override fun write(out: FactWriter) {
            out.put("late", late)
            out.put("bound", bound)
        }
    }

/** The kernel refused a batched call (or did not have it) and the link steps down: it sends as [send] and receives as [receive] say from now on. */
internal class BatchingSteppedDown
    @InternalIoApi
    constructor(
        val send: SendBatching,
        val receive: ReceiveBatching,
        override val at: Where.Link,
    ) : Fact(),
        DatagramObserved {
        override val level: Level get() = Level.Warning

        override fun write(out: FactWriter) {
            out.put("send", Shown(send.shown()))
            out.put("receive", Shown(receive.shown()))
        }
    }

/** [count] datagrams were larger than a receive slot of [slot] and were dropped since the last such fact. Data lost: a [Level.Warning]. */
internal class DatagramsTruncated
    @InternalIoApi
    constructor(
        val count: Long,
        val slot: ByteCount,
        override val at: Where.Link,
    ) : Fact(),
        DatagramObserved {
        override val level: Level get() = Level.Warning

        override fun write(out: FactWriter) {
            out.put("count", count)
            out.put("slot", slot)
        }
    }

/** One receive batch of [count] datagrams, [bytes] in all, went to the machine. A [Level.Debug] fact: one per batch, never one per datagram. */
internal class DatagramsReceived
    @InternalIoApi
    constructor(
        val count: Int,
        val bytes: ByteCount,
        override val at: Where.Link,
    ) : Fact(),
        DatagramObserved {
        override val level: Level get() = Level.Debug

        override fun write(out: FactWriter) {
            out.put("count", count)
            out.put("bytes", bytes)
        }
    }

/** One send call took [count] datagrams, [bytes] in all. A [Level.Debug] fact: one per call, never one per datagram. */
@InternalIoApi
class DatagramsSent
    @InternalIoApi
    constructor(
        val count: Int,
        val bytes: ByteCount,
        override val at: Where.Link,
    ) : Fact(),
        DatagramObserved {
        override val level: Level get() = Level.Debug

        override fun write(out: FactWriter) {
            out.put("count", count)
            out.put("bytes", bytes)
        }
    }

private fun SendBatching.shown(): String =
    when (this) {
        SendBatching.OneByOne -> "OneByOne"
        is SendBatching.Multi -> "Multi($maxDatagrams)"
        is SendBatching.Segmented -> "Segmented($maxDatagrams x $maxSegments)"
    }

private fun ReceiveBatching.shown(): String =
    when (this) {
        ReceiveBatching.OneByOne -> "OneByOne"
        is ReceiveBatching.Multi -> "Multi($max)"
        is ReceiveBatching.Coalesced -> "Coalesced($max)"
    }

/** A refusal as a word: its leaf, and the platform's number where it has no leaf. Never the platform's message text. */
private fun DatagramRefusal.shown(): String =
    when (this) {
        DatagramRefusal.NotNow.WouldBlock -> "WouldBlock"
        is DatagramRefusal.PeerRefusal.TooLarge.Over -> "TooLarge(${limit.inWholeBytes} B)"
        DatagramRefusal.PeerRefusal.TooLarge.LimitUnknown -> "TooLarge"
        DatagramRefusal.LinkRefusal.NetworkGone -> "NoRoute.Network"
        DatagramRefusal.PeerRefusal.Unreachable.Host -> "NoRoute.Host"
        DatagramRefusal.PeerRefusal.Unreachable.Port -> "PortUnreachable"
        DatagramRefusal.PeerRefusal.Unreachable.Interface -> "NoRoute.Interface"
        DatagramRefusal.NotNow.NoBuffers -> "NoBuffers"
        DatagramRefusal.PeerRefusal.NotPermitted -> "NotPermitted"
        DatagramRefusal.PeerRefusal.NoSuchEnd -> "NoSuchEnd"
        DatagramRefusal.LinkRefusal.Closed -> "Closed"
        DatagramRefusal.Address.InUse -> "Address.InUse"
        DatagramRefusal.Address.Unavailable -> "Address.Unavailable"
        DatagramRefusal.Address.FamilyUnsupported -> "Address.FamilyUnsupported"
        DatagramRefusal.Address.DualStackOnly -> "Address.DualStackOnly"
        DatagramRefusal.Address.NotPermitted -> "Address.NotPermitted"
        DatagramRefusal.Group.NotAGroup -> "Group.NotAGroup"
        DatagramRefusal.Group.NoSuchInterface -> "Group.NoSuchInterface"
        DatagramRefusal.Group.AlreadyJoined -> "Group.AlreadyJoined"
        DatagramRefusal.Group.NotJoined -> "Group.NotJoined"
        DatagramRefusal.Group.TooMany -> "Group.TooMany"
        DatagramRefusal.Group.SourceNotSupported -> "Group.SourceNotSupported"
        is DatagramRefusal.Group.Os -> "Group.Os($errno)"
        DatagramRefusal.Group.NotPermitted -> "Group.NotPermitted"
        DatagramRefusal.Pin.Unpinnable -> "Pin.Unpinnable"
        is DatagramRefusal.Pin.Refused -> "Pin.Refused(${cause.shown()})"
        DatagramRefusal.Descriptors.Process -> "Descriptors.Process"
        DatagramRefusal.Descriptors.System -> "Descriptors.System"
        is DatagramRefusal.LinkRefusal.Broken.CallRefused -> "CallRefused($call)"
        is DatagramRefusal.NativeAccessClosed -> "NativeAccessClosed($flag)"
        DatagramRefusal.LinkRefusal.Broken.Unsupported -> "Unsupported"
        DatagramRefusal.LinkRefusal.Broken.Invalid -> "Invalid"
        DatagramRefusal.LinkRefusal.Broken.OutOfMemory -> "OutOfMemory"
        DatagramRefusal.LinkRefusal.Broken.Io -> "Io"
        DatagramRefusal.IoUringUnavailable -> "IoUringUnavailable"
        is DatagramRefusal.LinkRefusal.Broken.Os -> "Os($errno)"
        is DatagramRefusal.LinkRefusal.Broken.Platform -> "Platform($domain, $code)"
    }

/** An address as the TCP layer shows a resolved one: the IP, then the port (an IPv6 one in brackets). */
private fun PeerKey.shown(): Shown =
    when (family) {
        PeerFamily.V4 -> {
            val v = ipv4
            Shown("${(v shr 24) and 0xFFu}.${(v shr 16) and 0xFFu}.${(v shr 8) and 0xFFu}.${v and 0xFFu}:$port")
        }
        PeerFamily.V6 -> {
            val hi = ipv6Hi
            val lo = ipv6Lo
            val groups = (0 until 8).joinToString(":") { i -> (((if (i < 4) hi else lo) shr ((3 - i % 4) * 16)) and 0xFFFFu).toString(16) }
            Shown("[$groups]:$port")
        }
        PeerFamily.Unknown -> Shown("unknown")
    }

/** Why a host's turn ran, as the host saw it against the time its last turn asked to be called at. */
@InternalIoApi
sealed interface TurnCause {
    /** The first turn, or the last one asked for no time: readiness, a poke or the owner started this one. */
    data object Woken : TurnCause

    /** The time the last turn asked for passed, and the turn ran [late] after it. */
    class TimerFired(
        val late: Duration,
    ) : TurnCause {
        override fun toString(): String = "TimerFired(late $late)"
    }

    /** The turn ran [early] before the time the last one asked for: a socket's readiness or a poke, not the timer. */
    class WokenBeforeTimer(
        val early: Duration,
    ) : TurnCause {
        override fun toString(): String = "WokenBeforeTimer(early $early)"
    }
}

/**
 * Turn number [turn] of the host's loop began, for [cause], on pass [at]'s own count (the fact's pass number). The order of these facts
 * with the sends, receives and membership changes is the order the loop saw them in. A [Level.Debug] fact: one per turn.
 */
@InternalIoApi
class HostTurned
    @InternalIoApi
    constructor(
        val turn: Long,
        val cause: TurnCause,
        override val at: Where.Link,
    ) : Fact(),
        DatagramObserved {
        override val level: Level get() = Level.Debug

        override fun write(out: FactWriter) {
            out.put("turn", turn)
            out.put("cause", Shown(cause.toString()))
        }
    }

/** A change in which links a host serves, seen by the host's loop. */
@InternalIoApi
sealed interface Membership {
    /** The link was added to the host. */
    data object Added : Membership

    /** The link was removed by its owner (its end is told as [LinkEnded]). */
    data object Removed : Membership

    /** The host was closed and every link with it. */
    data object HostClosed : Membership
}

/** The host's membership changed as [change] says, about the link [at]. A [Level.Debug] fact. */
@InternalIoApi
class HostMembership
    @InternalIoApi
    constructor(
        val change: Membership,
        override val at: Where.Link,
    ) : Fact(),
        DatagramObserved {
        override val level: Level get() = Level.Debug

        override fun write(out: FactWriter) = out.put("change", Shown(change.toString()))
    }
