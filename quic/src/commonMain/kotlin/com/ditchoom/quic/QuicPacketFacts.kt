@file:OptIn(ExperimentalSansIoApi::class, InternalQuicApi::class)

package com.ditchoom.quic

import com.ditchoom.buffer.ByteCount
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.put

// What a QUIC connection tells of its datagrams, timers and paths. Sizes are ByteCount, a datagram's content is never in a
// fact, and an address is never printed: a path is named by its family, its port and a short tag that tells two paths apart.

/**
 * A path as a fact names it: `v4:51234#a3f1`. The tag is four hex digits of a hash of the address, enough to tell the paths of
 * one connection apart and nothing a reader could turn back into an address.
 */
class PathLabel
    @InternalQuicApi
    constructor(
        /** 4, 6, or 0 when the family is unknown. */
        val family: Int,
        val port: Int,
        /** Sixteen bits of a hash of the address. */
        val tag: Int,
    ) {
        override fun equals(other: Any?): Boolean = other is PathLabel && other.family == family && other.port == port && other.tag == tag

        override fun hashCode(): Int = (31 * family + port) * 31 + tag

        override fun toString(): String = "v$family:$port#${(tag and 0xFFFF).toString(16).padStart(4, '0')}"
    }

/** A datagram of [size] arrived on [path] and went to the connection. Its content is never in a fact. A [Level.Debug] fact. */
@Value
class DatagramReceived
    @InternalQuicApi
    constructor(
        override val at: Where.Link,
        val size: ByteCount,
        val path: PathLabel,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Debug

        override fun write(out: FactWriter) {
            out.put("size", size)
            out.put("path", Shown(path.toString()))
        }
    }

/** A datagram of [size] was handed to the socket for [path]. A [Level.Debug] fact. */
@Value
class DatagramSent
    @InternalQuicApi
    constructor(
        override val at: Where.Link,
        val size: ByteCount,
        val path: PathLabel,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Debug

        override fun write(out: FactWriter) {
            out.put("size", size)
            out.put("path", Shown(path.toString()))
        }
    }

/** Why a datagram, or a DATAGRAM-frame message, was dropped without a word to anyone: the reason names the place that dropped it. */
enum class DropReason(
    val level: Level,
) {
    /** The connection wrote it for a path no socket of ours holds: a client's own address that is gone, or a server's unknown peer. */
    NoSocketForPath(Level.Warning),

    /** It came from an address a server connection does not follow, while it followed as many as it can. */
    TooManyPeerAddresses(Level.Warning),

    /** It arrived after its connection was over and was answered by the close the connection keeps, or not at all. */
    AfterConnectionEnded(Level.Debug),

    /** It arrived for a connection that ended while it waited to be read. */
    CopyRefusedAtEnd(Level.Debug),

    /** It named no connection, and was no Initial that could start one. */
    UnknownConnection(Level.Debug),

    /** A datagram that arrived while every receive slot was in use, and no memory could be had to hold a copy. */
    NoMemoryForCopy(Level.Warning),

    /** An Initial under 1200 bytes, which RFC 9000 section 14.1 says to discard. */
    UnderMinimumInitial(Level.Warning),

    /** An Initial dropped because the bound of handshakes in progress was reached. */
    AdmissionBoundReached(Level.Warning),

    /** An Initial dropped because the backlog of held Initials was full. */
    BacklogFull(Level.Warning),

    /** An Initial that carried a token which is malformed, forged or expired. */
    BadToken(Level.Warning),

    /** An Initial that came while the server was shutting down. */
    ServerNotAccepting(Level.Debug),

    /** 0-RTT that waited for an Initial that never started a connection, or the Initial was started without taking it. */
    EarlyDataUnclaimed(Level.Debug),

    /** An Initial dropped because its address already held its share of the unfinished handshakes while the server was nearly full (three quarters of its handshake bound). */
    AddressShareReached(Level.Warning),

    /** A reply (Retry, version negotiation, stateless reset, refusal) the server could not write. */
    ReplyUnsendable(Level.Warning),

    /** A DATAGRAM-frame message refused because the queue of messages to send was full. */
    MessageQueueFull(Level.Warning),

    /** A queued DATAGRAM-frame message pushed out by a newer one. */
    MessageEvicted(Level.Warning),

    /** A DATAGRAM-frame message that waited past its time to live, on its way out. */
    MessageExpiredOutgoing(Level.Warning),

    /** A DATAGRAM-frame message that waited past its time to live, on its way in. */
    MessageExpiredIncoming(Level.Warning),

    /** A DATAGRAM-frame message too large to send on any path now. */
    MessageUnsendable(Level.Warning),

    /** DATAGRAM-frame messages dropped as the connection closed. */
    MessagesDroppedAtClose(Level.Warning),

    /** DATAGRAM-frame messages the app never took, dropped as the connection ended. */
    MessagesUnreadAtEnd(Level.Warning),

    /** DATAGRAM-frame messages that arrived faster than the app took them and were dropped. */
    MessagesOverflowed(Level.Warning),
}

/** A datagram or message was dropped for [why]; [size] and [path] when the place that dropped it knew them. */
@Value
class Dropped
    @InternalQuicApi
    constructor(
        override val at: Where,
        val why: DropReason,
        val size: ByteCount?,
        val path: PathLabel?,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = why.level

        override fun write(out: FactWriter) {
            out.put("why", Shown(why.name))
            if (size != null) out.put("size", size)
            if (path != null) out.put("path", Shown(path.toString()))
        }
    }

/** The connection's deadline fell due and quiche's timer ran. A [Level.Debug] fact. */
@Value
class TimerFired
    @InternalQuicApi
    constructor(
        override val at: Where.Link,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Debug

        override fun write(out: FactWriter) = Unit
    }

/** quiche declared [packets] more packets lost on the active path since the last time the timer was looked at; [total] so far. */
@Value
class LossDetected
    @InternalQuicApi
    constructor(
        override val at: Where.Link,
        val packets: Long,
        val total: Long,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Info

        override fun write(out: FactWriter) {
            out.put("packets", packets)
            out.put("total", total)
        }
    }

/** The probe timer expired [expired] more times on the active path, [total] in all: the peer did not answer in time. */
@Value
class ProbeTimeout
    @InternalQuicApi
    constructor(
        override val at: Where.Link,
        val expired: Long,
        val total: Long,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = Level.Info

        override fun write(out: FactWriter) {
            out.put("expired", expired)
            out.put("total", total)
        }
    }

/** What happened to a connection's path, as the connection's own bookkeeping names it. */
enum class PathMoveStep {
    Moved,
    Migrated,
    Refused,
    OpenRefused,
    LentRefused,
    NoSecond,
    Unpinnable,
    PinnedRefused,
    Skipped,
    Unpinned,
    SecondLost,
    ProbeFailed,
    Abandoned,
    Reprobed,
    Challenged,
    PushedOut,
    PushAtCapacity,
    PushRefused,
    Held,
    Unconfirmed,
    Silent,
    Answering,
    Pinged,
    Rebind,
    RebindStale,
    RebindServed,
    RebindHeld,
    RebindForbidden,
    RebindGaveUp,

    /** The socket a landed move left was closed: reading it failed for good, a further move needed the slot (read empty first), or its move was given up. */
    LeftClosedSocketFailed,
    LeftClosedFurtherMove,
    LeftClosedMoveGivenUp,

    /** A reopen of the carrying socket on another network was refused: the old socket carries on and is probed at once. */
    ReopenKept,

    /**
     * The carrying socket failed for good (the system took it, or its network went) and the connection has no path now. It lives on, asks for
     * another socket at once and again until one carries ([Migrated]), and ends only when its idle timeout passes.
     */
    SocketLost,

    /** A path opened ahead of any need answered, and stays open beside the one that carries ([QuicMultipath.OneSpare]). */
    @ExperimentalMultipathApi
    KeptBeside,
    ;

    /** How much the step matters: a refusal, a failed probe and a silent path are warnings; the rest is told as it happens. */
    val level: Level
        get() =
            when (this) {
                Refused, OpenRefused, LentRefused, NoSecond, Unpinnable, PinnedRefused, ProbeFailed, Abandoned, SecondLost, Silent,
                PushRefused, RebindForbidden, RebindGaveUp, ReopenKept, SocketLost,
                -> Level.Warning
                else -> Level.Info
            }
}

/** The connection's path changed a step: a probe, a move, a refusal to move, silence or an answer. [at] is the connection. */
@Value
class PathStepTaken
    @InternalQuicApi
    constructor(
        override val at: Where.Link,
        val step: PathMoveStep,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = step.level

        override fun write(out: FactWriter) = out.put("step", Shown(step.name))
    }

/** What a connection was told about the network under it. */
enum class NetworkChangeKind {
    /** A usable network appeared where there was none. */
    Usable,

    /** The usable network changed to another one under the carrying socket's address: a socket on a port of its own is asked for on it. */
    Rehomed,

    /** No usable network at all. */
    Gone,

    /** A usable network without the local address the connection's socket is bound to, which it does not follow. */
    Moved,

    /** The network the connection's socket is pinned to is gone. */
    PinnedLost,

    /** The system said something of a network it calls usable as before, while the path was silent: the path was probed for it. */
    News,
    ;

    /** A network with nothing to carry the connection is a warning. */
    val level: Level get() = if (this == Gone || this == PinnedLost) Level.Warning else Level.Info
}

/** The device's network changed under the connection: it was told [change]. */
@Value
class NetworkTold
    @InternalQuicApi
    constructor(
        override val at: Where.Link,
        val change: NetworkChangeKind,
    ) : Fact(),
        QuicObserved {
        override val level: Level get() = change.level

        override fun write(out: FactWriter) = out.put("change", Shown(change.name))
    }
