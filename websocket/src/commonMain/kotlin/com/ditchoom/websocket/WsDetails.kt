package com.ditchoom.websocket

import com.ditchoom.http.AnsweredLater
import com.ditchoom.http.RetryHint
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.Handle
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.SpecRef
import com.ditchoom.outcome.Value
import com.ditchoom.outcome.describe
import com.ditchoom.sansio.Conformance
import com.ditchoom.sansio.Tolerable
import com.ditchoom.sansio.Violation

/**
 * Every failure of this module that is not an [End]: the dial ([WsDialFailure]), the upgrade ([WsRefusal]) and a send of text ([WsTextRefused]).
 * Ask [kind] first.
 */
@OptIn(ProtocolAuthor::class)
public sealed interface WebSocketFailure : Failure

/** The WebSocket frame kinds an end names (`End.Truncated.at`, `End.Violated.at`). */
public object WsFrames {
    /** A data frame (text, binary or continuation). */
    public val Data: FrameKind = FrameKind(0x5753_0002)

    /** A frame header. */
    public val Header: FrameKind = FrameKind(0x5753_0003)

    /** A close frame. */
    public val Close: FrameKind = FrameKind(0x5753_0004)
}

/** WebSocket's own reasons a link is gone when nobody ended it (`End.Lost.why`). */
public object WsLoss {
    // 0x5753_0001 was HandshakeTimedOut, now the shared LossKind.HandshakeUnanswered; never reuse the id.

    /** The upgrade's HTTP/1.1 exchange ended before it answered either way. */
    public val HandshakeEnded: LossKind = LossKind(0x5753_0002)

    /** The close handshake: the peer's close frame, or the link's end after it, did not come in time. */
    public val CloseTimedOut: LossKind = LossKind(0x5753_0003)

    // 0x5753_0004 was Crashed, now End.Threw holding what was thrown; never reuse the id.
}

/**
 * Which rule of RFC 6455 or RFC 7692 the peer broke: an [End.Violated] whose [code] is the close code the carrier sent
 * for it. Constants only; an open set.
 */
public sealed class WsViolation private constructor(
    public val id: Int,
    private val name: String,
    override val code: WsCloseCode,
    section: String,
    override val at: FrameKind,
    private val meaning: String,
) : Violation {
    override val spec: SpecRef = SpecRef(section)

    override val path: String get() = "WebSocket/$name"

    override val evidence: Evidence get() = Evidence.None

    /**
     * The log line: the standard rendering of a violated rule, with the frame kind by name (`Data`, not 1465909250) and what the rule says in plain words after it, so that a
     * line says "a compressed message that does not inflate" and not only `InflateFailed`.
     */
    override fun toString(): String =
        "Failure/End/Broke/Violated/$path(code=${code.describe()}, spec=$spec, at=${frameName(at)}, evidence=$evidence): $meaning"

    /**
     * A rule an app may relax: its constant's static type is this, so `tolerate` takes it and takes no other. Only
     * [InvalidUtf8] is one: a security rule (masking, framing) has the plain [WsViolation] type and cannot be tolerated.
     * A class, not an interface, because the constants are instances of [WsViolation]; [WsTolerable] is the alias a
     * protocol with an interface hierarchy writes.
     */
    @Handle
    public class Relaxable internal constructor(
        id: Int,
        name: String,
        code: WsCloseCode,
        section: String,
        at: FrameKind,
        meaning: String,
    ) : WsViolation(id, name, code, section, at, meaning),
        WsTolerable

    private class Fixed(
        id: Int,
        name: String,
        code: WsCloseCode,
        section: String,
        at: FrameKind,
        meaning: String,
    ) : WsViolation(id, name, code, section, at, meaning)

    public companion object {
        /** A frame from the server was masked (§5.1). */
        public val MaskedFrame: WsViolation get() = Rules.MaskedFrame

        /** RSV2 or RSV3 set, or RSV1 without permessage-deflate, on a control frame or on a continuation (§5.2, RFC 7692 §6). */
        public val ReservedBits: WsViolation get() = Rules.ReservedBits

        /** An opcode the spec reserves (§5.2). */
        public val ReservedOpcode: WsViolation get() = Rules.ReservedOpcode

        /** A control frame without FIN, or with more than 125 bytes (§5.5). */
        public val BadControlFrame: WsViolation get() = Rules.BadControlFrame

        /** A continuation frame with no message to continue (§5.4). */
        public val UnexpectedContinuation: WsViolation get() = Rules.UnexpectedContinuation

        /** A new text or binary frame while a fragmented message was still open (§5.4). */
        public val ExpectedContinuation: WsViolation get() = Rules.ExpectedContinuation

        /** Text that is not UTF-8, in a message or a close reason (§8.1). */
        public val InvalidUtf8: Relaxable get() = Rules.InvalidUtf8

        /** A close frame of one byte, or with a code no close frame may carry (§5.5.1, §7.4). */
        public val BadClose: WsViolation get() = Rules.BadClose

        /** A compressed message that does not inflate (RFC 7692 §7.2.2). */
        public val InflateFailed: WsViolation get() = Rules.InflateFailed

        /** A payload length with its most significant bit set (§5.2). */
        public val BadLength: WsViolation get() = Rules.BadLength

        /** A data frame after the peer's close frame (§5.5.1). */
        public val DataAfterClose: WsViolation get() = Rules.DataAfterClose
    }

    /**
     * The constants themselves, beside the companion and not in it: they are instances of subclasses, and a class whose initialiser makes
     * its own subclass can keep two threads waiting for each other that each touch one of the two first.
     */
    private object Rules {
        val MaskedFrame: WsViolation =
            Fixed(
                1,
                "MaskedFrame",
                WsCloseCode.ProtocolError,
                "RFC 6455 section 5.1",
                WsFrames.Header,
                "the server sent a frame with the mask bit set",
            )

        val ReservedBits: WsViolation =
            Fixed(
                2,
                "ReservedBits",
                WsCloseCode.ProtocolError,
                "RFC 6455 section 5.2",
                WsFrames.Header,
                "a reserved bit (RSV1 without compression, RSV2 or RSV3) was set",
            )

        val ReservedOpcode: WsViolation =
            Fixed(
                3,
                "ReservedOpcode",
                WsCloseCode.ProtocolError,
                "RFC 6455 section 5.2",
                WsFrames.Header,
                "the frame has an opcode the specification reserves",
            )

        val BadControlFrame: WsViolation =
            Fixed(
                4,
                "BadControlFrame",
                WsCloseCode.ProtocolError,
                "RFC 6455 section 5.5",
                WsFrames.Header,
                "a control frame was fragmented or longer than 125 bytes",
            )

        val UnexpectedContinuation: WsViolation =
            Fixed(
                5,
                "UnexpectedContinuation",
                WsCloseCode.ProtocolError,
                "RFC 6455 section 5.4",
                WsFrames.Data,
                "a continuation frame came with no message to continue",
            )

        val ExpectedContinuation: WsViolation =
            Fixed(
                6,
                "ExpectedContinuation",
                WsCloseCode.ProtocolError,
                "RFC 6455 section 5.4",
                WsFrames.Data,
                "a new text or binary frame came while a fragmented message was still open",
            )

        val InvalidUtf8: Relaxable =
            Relaxable(7, "InvalidUtf8", WsCloseCode.InvalidPayload, "RFC 6455 section 8.1", WsFrames.Data, "text that is not valid UTF-8")

        val BadClose: WsViolation =
            Fixed(
                8,
                "BadClose",
                WsCloseCode.ProtocolError,
                "RFC 6455 section 7.4",
                WsFrames.Close,
                "a close frame of one byte, or with a code no close frame may carry",
            )

        val InflateFailed: WsViolation =
            Fixed(
                9,
                "InflateFailed",
                WsCloseCode.InvalidPayload,
                "RFC 7692 section 7.2.2",
                WsFrames.Data,
                "corrupt data: a compressed message that does not inflate",
            )

        val BadLength: WsViolation =
            Fixed(
                10,
                "BadLength",
                WsCloseCode.ProtocolError,
                "RFC 6455 section 5.2",
                WsFrames.Header,
                "a payload length with its most significant bit set",
            )

        val DataAfterClose: WsViolation =
            Fixed(
                11,
                "DataAfterClose",
                WsCloseCode.ProtocolError,
                "RFC 6455 section 5.5.1",
                WsFrames.Data,
                "a data frame after the peer's close frame",
            )
    }
}

private fun frameName(kind: FrameKind): String =
    when (kind) {
        WsFrames.Data -> "Data"
        WsFrames.Header -> "Header"
        WsFrames.Close -> "Close"
        else -> kind.toString()
    }

/** The relaxable leaves of [WsViolation]: what `WsRequest.tolerate` takes. */
public interface WsTolerable :
    Violation,
    Tolerable<WsViolation>

/** What WebSocket declares about its violations: every leaf, and the one that may be relaxed. */
public object WsConformance : Conformance<WsViolation> {
    override val protocol: String get() = "WebSocket"
    override val leaves: List<WsViolation> =
        listOf(
            WsViolation.MaskedFrame,
            WsViolation.ReservedBits,
            WsViolation.ReservedOpcode,
            WsViolation.BadControlFrame,
            WsViolation.UnexpectedContinuation,
            WsViolation.ExpectedContinuation,
            WsViolation.InvalidUtf8,
            WsViolation.BadClose,
            WsViolation.InflateFailed,
            WsViolation.BadLength,
            WsViolation.DataAfterClose,
        )
}

/**
 * Why the upgrade was refused: the call cannot succeed as sent. [Status] when the server answered
 * something other than 101; [Invalid] when it answered 101 in a way RFC 6455 §4.1 says the client must refuse.
 */
public sealed interface WsRefusal : WebSocketFailure {
    /** The server answered [status] instead of 101, with [reason] as its text, if any. [retryAfter] is when it said to ask again (`Retry-After`). */
    @Value
    public class Status(
        public val status: com.ditchoom.http.Status,
        public val reason: PeerReason,
        public val retryAfter: RetryHint,
    ) : WsRefusal {
        /**
         * What the status says: the kind of the same answer to an HTTP call, so 401 is [FailureKind.Declined.LoginNeeded], and 503 is
         * [FailureKind.Busy] for as long as [retryAfter] says.
         */
        override val kind: FailureKind get() = AnsweredLater(status, retryAfter, Evidence.None).kind

        override fun toString(): String = "Failure/WebSocket/Refusal/Status($status, retryAfter=$retryAfter)"
    }

    /** The 101 broke the rule [fault]. */
    @Value
    public class Invalid(
        public val fault: HandshakeFault,
    ) : WsRefusal {
        override val kind: FailureKind get() = FailureKind.peerBroken

        override fun toString(): String = "Failure/WebSocket/Refusal/Invalid($fault)"
    }
}

/** A rule of RFC 6455 §4.1 (and RFC 7692 §7.1) a 101 broke. Constants only; an open set. */
public class HandshakeFault private constructor(
    public val id: Int,
    private val name: String,
) {
    override fun toString(): String = "HandshakeFault.$name"

    public companion object {
        /** No `Upgrade: websocket`. */
        public val Upgrade: HandshakeFault = HandshakeFault(1, "Upgrade")

        /** No `Connection: upgrade`. */
        public val Connection: HandshakeFault = HandshakeFault(2, "Connection")

        /** `Sec-WebSocket-Accept` missing or not the key's digest. */
        public val Accept: HandshakeFault = HandshakeFault(3, "Accept")

        /** A subprotocol that was not offered. */
        public val Subprotocol: HandshakeFault = HandshakeFault(4, "Subprotocol")

        /** An extension that was not offered, or one offered twice. */
        public val Extension: HandshakeFault = HandshakeFault(5, "Extension")

        /** permessage-deflate parameters that were not offered or are out of range (RFC 7692 §7.1). */
        public val DeflateParameters: HandshakeFault = HandshakeFault(6, "DeflateParameters")
    }
}
