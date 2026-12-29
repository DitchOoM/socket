package com.ditchoom.outcome

import kotlin.jvm.JvmInline

// The open sets of the tree: value classes with constants, so a later release adds a kind without breaking a `when`
// (which therefore keeps an `else`). Ids 0...0xFFFF belong to this module; a protocol's own kinds carry its prefix in
// the upper half.

/** What was full when a call answered [Busy]. */
@JvmInline
public value class BusyKind(
    public val id: Int,
) {
    override fun toString(): String =
        when (this) {
            Queue -> "Queue"
            FlowWindow -> "FlowWindow"
            Sender -> "Sender"
            PacketIds -> "PacketIds"
            Streams -> "Streams"
            else -> "BusyKind($id)"
        }

    public companion object {
        /** An outbound or inbound queue. */
        public val Queue: BusyKind = BusyKind(1)

        /** The peer's flow-control window. */
        public val FlowWindow: BusyKind = BusyKind(2)

        /** The sender: another send is in flight. */
        public val Sender: BusyKind = BusyKind(3)

        /** Every packet id is in use. */
        public val PacketIds: BusyKind = BusyKind(4)

        /** As many streams are open on the connection as the peer allows. */
        public val Streams: BusyKind = BusyKind(5)
    }
}

/** Why a link that was up is gone, when nobody ended it. */
@JvmInline
public value class LossKind(
    public val id: Int,
) {
    override fun toString(): String =
        when (this) {
            IdleTimeout -> "IdleTimeout"
            KeepAliveUnanswered -> "KeepAliveUnanswered"
            NetworkGone -> "NetworkGone"
            StatelessReset -> "StatelessReset"
            Other -> "Other"
            MessageBoundary -> "MessageBoundary"
            EndUnconfirmed -> "EndUnconfirmed"
            HandshakeUnanswered -> "HandshakeUnanswered"
            PeerUnanswered -> "PeerUnanswered"
            DestroyedByOs -> "DestroyedByOs"
            CallSilent -> "CallSilent"
            else -> protocolLossName(id)
        }

    public companion object {
        public val IdleTimeout: LossKind = LossKind(1)
        public val KeepAliveUnanswered: LossKind = LossKind(2)
        public val NetworkGone: LossKind = LossKind(3)
        public val StatelessReset: LossKind = LossKind(4)
        public val Other: LossKind = LossKind(5)

        /** Where a message in the stream ends can no longer be told, so nothing after it can be read. */
        public val MessageBoundary: LossKind = LossKind(6)

        /**
         * The connection closed, and the peer did not confirm that it had sent everything (over TLS, with `close_notify`).
         * What came may be whole or cut short.
         */
        public val EndUnconfirmed: LossKind = LossKind(7)

        /**
         * The other side never answered our handshake within its deadline: an MQTT CONNACK, a WebSocket upgrade's 101, an
         * HTTP/2 server preface, a QUIC handshake.
         */
        public val HandshakeUnanswered: LossKind = LossKind(8)

        /**
         * The operating system's TCP gave up on a peer that stopped answering: its retransmissions, its zero-window probes or its
         * keep-alive probes went unanswered. The kernel reports it as `ETIMEDOUT`, or as the last ICMP error it heard while it kept
         * retrying (host or network unreachable), so those are the same event. Retrying on the same network may work; a change of
         * network is the better hint.
         */
        public val PeerUnanswered: LossKind = LossKind(9)

        /**
         * The operating system destroyed the socket itself: Android's `netd` closing the sockets of an address that was removed or of
         * an app that lost network access, Linux's `SOCK_DESTROY`, or Apple's defunct sockets. Neither side ended it, and the peer
         * said nothing.
         */
        public val DestroyedByOs: LossKind = LossKind(10)

        /**
         * Our side ended a request or a stream because the peer moved no byte of it for as long as the call's silence limit allows
         * (the HTTP client's `Silence`). Neither a reset by the peer nor a cut link: the peer stayed connected and said nothing.
         */
        public val CallSilent: LossKind = LossKind(11)
    }
}

/** A protocol's frame kind; each protocol declares its own constants (ids above 0xFFFF carry its prefix). */
@JvmInline
public value class FrameKind(
    public val id: Int,
) {
    /**
     * `FrameKind.None`, `FrameKind(2)` for an id of this module's range, and for a protocol's own `FrameKind(WS:2)`: the two letters that
     * its prefix spells (`0x5753` is `WS`) and the number below them, so that a log line names the protocol. A prefix that is no two letters
     * or digits prints as `FrameKind(0x1234:2)`.
     */
    override fun toString(): String =
        when {
            this == None -> "FrameKind.None"
            id ushr 16 == 0 -> "FrameKind($id)"
            else -> "FrameKind(${prefixText(id ushr 16)}:${id and 0xFFFF})"
        }

    private fun prefixText(prefix: Int): String {
        val high = prefix ushr 8
        val low = prefix and 0xFF
        val letters = high.isLetterOrDigitCode() && low.isLetterOrDigitCode()
        return if (letters) "${high.toChar()}${low.toChar()}" else "0x${prefix.toString(16)}"
    }

    private fun Int.isLetterOrDigitCode(): Boolean = this in '0'.code..'9'.code || this in 'A'.code..'Z'.code || this in 'a'.code..'z'.code

    public companion object {
        /** Not at a frame: a failure of the link itself. */
        public val None: FrameKind = FrameKind(0)
    }
}

/**
 * One bound a local setting or a peer's use passed. A protocol declares its own with its prefix above 0xFFFF, and the bit `0x8000` when it is what
 * this side sends that is bounded: then it is the caller's to change ([End.Overrun]).
 */
@JvmInline
public value class Limit(
    public val id: Int,
) {
    /** Whether the caller gives it, or passed it with what it sent: this module's, and a protocol's own with the bit `0x8000`. */
    internal val isOfTheCaller: Boolean get() = id ushr 16 == 0 || id and 0x8000 != 0

    override fun toString(): String =
        when (this) {
            MessageBytes -> "MessageBytes"
            HeldBytes -> "HeldBytes"
            HeldMessages -> "HeldMessages"
            InFlightOps -> "InFlightOps"
            QueuedSendBytes -> "QueuedSendBytes"
            else -> "Limit($id)"
        }

    public companion object {
        public val MessageBytes: Limit = Limit(1)
        public val HeldBytes: Limit = Limit(2)
        public val HeldMessages: Limit = Limit(3)
        public val InFlightOps: Limit = Limit(4)
        public val QueuedSendBytes: Limit = Limit(5)
    }
}

/**
 * A feature the peer and this side must both have agreed to, named in [NotNegotiated]. Outcome names none: a protocol declares
 * its own, with its prefix above 0xFFFF (`QuicFeatures`, `HttpFeatures`).
 */
@JvmInline
public value class Feature(
    public val id: Int,
) {
    override fun toString(): String = "Feature($id)"
}
