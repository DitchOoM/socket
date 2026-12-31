package com.ditchoom.websocket

import com.ditchoom.outcome.CodeDecoder
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Value
import com.ditchoom.outcome.WireCode
import kotlin.jvm.JvmInline

/**
 * A WebSocket close code (RFC 6455 §7.4): the [WireCode] a WebSocket [com.ditchoom.outcome.End] carries. The standard
 * codes are singletons; a code the spec reserves for libraries, frameworks or applications is [Registered] or
 * [Private]; any other value is [Unrecognized]. Closed: a `when` over it needs no `else`.
 */
public sealed interface WsCloseCode : WireCode {
    /** The code as it travels on the wire. */
    public val raw: Int

    override val wire: Long get() = raw.toLong()

    /**
     * What the code says to do (the decided table). 1000 and 1001, and every code not named here: [FailureKind.NoConnection]; 1008 and 3003:
     * [FailureKind.Declined]; 1012 and 1013 (restart, try again later): [FailureKind.Busy]; 1002, 1003, 1007 and 1011: [FailureKind.PeerBroken];
     * 1009: [FailureKind.WrongCall] (we sent too much); 3000 (unauthorized): [FailureKind.Declined.LoginNeeded].
     */
    override val kind: FailureKind
        get() =
            when (raw) {
                1008, 3003 -> FailureKind.declined
                1012, 1013 -> FailureKind.busy
                1002, 1003, 1007, 1011 -> FailureKind.peerBroken
                1009 -> FailureKind.wrongCall
                3000 -> FailureKind.loginNeeded
                else -> FailureKind.noConnection
            }

    public companion object {
        /** The [CodeDecoder] a WebSocket link uses by default: the codes of RFC 6455 §7.4 as [WsCloseCode]. */
        public val Decoder: CodeDecoder = CodeDecoder { wire -> of(wire.toInt()) }

        /** [raw] (a close frame's code, or one the carrier chose) as a [WsCloseCode]. */
        public fun of(raw: Int): WsCloseCode =
            when (raw) {
                1000 -> Normal
                1001 -> GoingAway
                1002 -> ProtocolError
                1003 -> UnsupportedData
                1005 -> NoStatus
                1006 -> Abnormal
                1007 -> InvalidPayload
                1008 -> PolicyViolation
                1009 -> MessageTooBig
                1010 -> MandatoryExtension
                1011 -> InternalError
                in 3000..3999 -> Registered(raw)
                in 4000..4999 -> Private(raw)
                else -> Unrecognized(raw)
            }
    }

    /** 1000: the purpose of the connection was fulfilled. */
    public data object Normal : WsCloseCode {
        override val raw: Int get() = 1000

        override val name: String get() = "Normal"

        override fun toString(): String = "Normal"
    }

    /** 1001: the endpoint is going away (a server shutting down, a page navigated away). */
    public data object GoingAway : WsCloseCode {
        override val raw: Int get() = 1001

        override val name: String get() = "GoingAway"

        override fun toString(): String = "GoingAway"
    }

    /** 1002: a protocol error. */
    public data object ProtocolError : WsCloseCode {
        override val raw: Int get() = 1002

        override val name: String get() = "ProtocolError"

        override fun toString(): String = "ProtocolError"
    }

    /** 1003: a data type the endpoint cannot accept. */
    public data object UnsupportedData : WsCloseCode {
        override val raw: Int get() = 1003

        override val name: String get() = "UnsupportedData"

        override fun toString(): String = "UnsupportedData"
    }

    /** 1005: the close frame carried no code. Never sent. */
    public data object NoStatus : WsCloseCode {
        override val raw: Int get() = 1005

        override val name: String get() = "NoStatus"

        override fun toString(): String = "NoStatus"
    }

    /** 1006: the connection ended without a close frame. Never sent. */
    public data object Abnormal : WsCloseCode {
        override val raw: Int get() = 1006

        override val name: String get() = "Abnormal"

        override fun toString(): String = "Abnormal"
    }

    /** 1007: data inconsistent with the message type (invalid UTF-8 in text, a payload that does not inflate). */
    public data object InvalidPayload : WsCloseCode {
        override val raw: Int get() = 1007

        override val name: String get() = "InvalidPayload"

        override fun toString(): String = "InvalidPayload"
    }

    /** 1008: a message that violates the endpoint's policy. */
    public data object PolicyViolation : WsCloseCode {
        override val raw: Int get() = 1008

        override val name: String get() = "PolicyViolation"

        override fun toString(): String = "PolicyViolation"
    }

    /** 1009: a message too big to process. */
    public data object MessageTooBig : WsCloseCode {
        override val raw: Int get() = 1009

        override val name: String get() = "MessageTooBig"

        override fun toString(): String = "MessageTooBig"
    }

    /** 1010: the server did not negotiate an extension the client needs. */
    public data object MandatoryExtension : WsCloseCode {
        override val raw: Int get() = 1010

        override val name: String get() = "MandatoryExtension"

        override fun toString(): String = "MandatoryExtension"
    }

    /** 1011: the server met a condition that kept it from fulfilling the request. */
    public data object InternalError : WsCloseCode {
        override val raw: Int get() = 1011

        override val name: String get() = "InternalError"

        override fun toString(): String = "InternalError"
    }

    /** 3000–3999: registered with IANA for libraries and frameworks. */
    @Value
    public class Registered(
        override val raw: Int,
    ) : WsCloseCode {
        override fun equals(other: Any?): Boolean = other is Registered && other.raw == raw

        override fun hashCode(): Int = raw

        /** The IANA name where the registry has one (3000 `Unauthorized`, 3003 `Forbidden`, 3008 `Timeout`); `Registered` for the rest. */
        override val name: String get() = registeredName(raw)

        override fun toString(): String = "Registered($raw)"
    }

    /** 4000–4999: private use, agreed between the application's two ends. */
    @Value
    public class Private(
        override val raw: Int,
    ) : WsCloseCode {
        override fun equals(other: Any?): Boolean = other is Private && other.raw == raw

        override fun hashCode(): Int = raw

        override val name: String get() = "Private"

        override fun toString(): String = "Private($raw)"
    }

    /** Any other value: one the spec does not define (1004, 1012–2999 and the rest). */
    @Value
    public class Unrecognized(
        override val raw: Int,
    ) : WsCloseCode {
        override fun equals(other: Any?): Boolean = other is Unrecognized && other.raw == raw

        override fun hashCode(): Int = raw

        /** The IANA name of a code the spec's own list leaves out (1012 `ServiceRestart`, 1013 `TryAgainLater`, 1014 `BadGateway`, 1015 `TlsHandshake`); `Unrecognized` for the rest. */
        override val name: String get() = unrecognizedName(raw)

        override fun toString(): String = "Unrecognized($raw)"
    }
}

/** What IANA's "WebSocket Close Code Number Registry" calls a code of 3000 to 3999, for a log line; `Registered` when it names none. */
private fun registeredName(raw: Int): String =
    when (raw) {
        3000 -> "Unauthorized"
        3003 -> "Forbidden"
        3008 -> "Timeout"
        else -> "Registered"
    }

/** What IANA calls a code below 3000 that RFC 6455 does not define, for a log line; `Unrecognized` when it names none. */
private fun unrecognizedName(raw: Int): String =
    when (raw) {
        1012 -> "ServiceRestart"
        1013 -> "TryAgainLater"
        1014 -> "BadGateway"
        1015 -> "TlsHandshake"
        else -> "Unrecognized"
    }

/** Whether [raw] may travel in a close frame in either direction (RFC 6455 §7.4.1, §7.4.2): what a peer may send us. */
internal fun isCloseFrameCode(raw: Int): Boolean = raw in 1000..1003 || raw in 1007..1011 || raw in 3000..4999

/**
 * A close code we may put in a close frame (RFC 6455 §7.4): 1000–1003, 1007–1011 and 3000–4999. 1005, 1006 and 1015 are
 * reserved to say what happened where no code travelled, so no value of this type is one of them; every other number is
 * refused by [of]. A value exists only through [of] or a named code, so a close verb that takes one cannot be asked to
 * send a code no peer may accept.
 */
@JvmInline
public value class SendableCloseCode private constructor(
    /** The code as it travels on the wire. */
    public val raw: Int,
) {
    /** The code as the [WsCloseCode] an [com.ditchoom.outcome.End] carries. */
    public val code: WsCloseCode get() = WsCloseCode.of(raw)

    override fun toString(): String = "SendableCloseCode($raw)"

    /** What [of] made: the code, or why the number is none. */
    public sealed interface Made {
        /** [code] is the code asked for. */
        @Value
        public class Ok(
            public val code: SendableCloseCode,
        ) : Made

        /** 1005, 1006 or 1015: reserved to report an absent code, an abnormal end or a failed TLS handshake; never sent (§7.4.1). */
        @Value
        public class Reserved(
            public val raw: Int,
        ) : Made

        /** A number no close frame may carry: 1004, 1012–2999 (outside the sendable ranges), below 1000 or above 4999. */
        @Value
        public class Unassigned(
            public val raw: Int,
        ) : Made
    }

    public companion object {
        /** 1000. */
        public val Normal: SendableCloseCode = SendableCloseCode(1000)

        /** 1001. */
        public val GoingAway: SendableCloseCode = SendableCloseCode(1001)

        /** 1002. */
        public val ProtocolError: SendableCloseCode = SendableCloseCode(1002)

        /** 1003. */
        public val UnsupportedData: SendableCloseCode = SendableCloseCode(1003)

        /** 1007. */
        public val InvalidPayload: SendableCloseCode = SendableCloseCode(1007)

        /** 1008. */
        public val PolicyViolation: SendableCloseCode = SendableCloseCode(1008)

        /** 1009. */
        public val MessageTooBig: SendableCloseCode = SendableCloseCode(1009)

        /** 1010. */
        public val MandatoryExtension: SendableCloseCode = SendableCloseCode(1010)

        /** 1011. */
        public val InternalError: SendableCloseCode = SendableCloseCode(1011)

        /** The code [raw], or the refusal of a number that is none. */
        public fun of(raw: Int): Made =
            when {
                raw == 1005 || raw == 1006 || raw == 1015 -> Made.Reserved(raw)
                isCloseFrameCode(raw) -> Made.Ok(SendableCloseCode(raw))
                else -> Made.Unassigned(raw)
            }
    }
}

/**
 * The reason of a close frame: UTF-8 text of at most [MAX_UTF8_BYTES] bytes (a control frame's payload is at most 125, and
 * the code takes 2; RFC 6455 §5.5, §5.5.1). Made by [of], which refuses a longer one instead of cutting it.
 */
@JvmInline
public value class CloseReason private constructor(
    /** The text, whose UTF-8 form is at most [MAX_UTF8_BYTES] bytes. */
    public val text: String,
) {
    override fun toString(): String = "CloseReason($text)"

    /** What [of] made: the reason, or how long the text was. */
    public sealed interface Made {
        /** [reason] is the reason asked for. */
        @Value
        public class Ok(
            public val reason: CloseReason,
        ) : Made

        /** The text is [utf8Bytes] bytes in UTF-8, more than [MAX_UTF8_BYTES]. */
        @Value
        public class TooLong(
            public val utf8Bytes: Int,
        ) : Made
    }

    public companion object {
        /** The most bytes of UTF-8 a close frame's reason may hold: 125 less the 2 of the code. */
        public const val MAX_UTF8_BYTES: Int = 123

        /** No reason. */
        public val None: CloseReason = CloseReason("")

        /** [text] as a reason, or [Made.TooLong]. */
        public fun of(text: String): Made {
            val bytes = utf8Length(text)
            return if (bytes <= MAX_UTF8_BYTES) Made.Ok(CloseReason(text)) else Made.TooLong(bytes)
        }
    }
}

/** The bytes [text] takes in UTF-8 (a lone surrogate counted as three, the most an encoder writes for it). */
internal fun utf8Length(text: String): Int {
    var bytes = 0
    var i = 0
    while (i < text.length) {
        val c = text[i].code
        bytes +=
            when {
                c < 0x80 -> {
                    1
                }

                c < 0x800 -> {
                    2
                }

                c in 0xD800..0xDBFF && i + 1 < text.length && text[i + 1].code in 0xDC00..0xDFFF -> {
                    i++
                    4
                }

                else -> {
                    3
                }
            }
        i++
    }
    return bytes
}
