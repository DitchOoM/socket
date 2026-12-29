package com.ditchoom.outcome

import kotlin.jvm.JvmInline

/**
 * The code a stream or link ended with, for a close and for a reset alike. Exactly two shapes: [None], a transport that
 * carries no code, and a [WireCode], the number a protocol puts on the wire. A `when` over it needs no `else`. No
 * protocol is named here: a transport without codes says [None], a protocol with them implements [WireCode].
 */
public sealed interface EndCode {
    /** What an end by the peer with this code means to the caller. */
    public val kind: FailureKind

    /** This transport carries no code, so there is nothing to put in a [WireCode]. */
    public object None : EndCode {
        override val kind: FailureKind get() = FailureKind.noConnection

        override fun toString(): String = "EndCode.None"
    }
}

/**
 * A code the protocol numbers on the wire. Each protocol implements it with its own sealed type, an `Unknown(wire)` leaf
 * included, so a `when` over that type needs no `else` and an off-spec number still has a value.
 */
public interface WireCode : EndCode {
    /** The number on the wire. */
    public val wire: Long

    /** The code's name, as the protocol's specification spells it (`CANCEL`, `H3_REQUEST_CANCELLED`). */
    public val name: String

    /**
     * The base in which the protocol's own documents write its numbers, which is the base a log line shows: [CodeBase.Hex] unless the protocol
     * says otherwise (HTTP/2 and QUIC write `0x8`; an HTTP status and a WebSocket close code are written `404` and `1007`).
     */
    public val written: CodeBase get() = CodeBase.Hex

    /**
     * [FailureKind.NoConnection] unless the protocol says otherwise: its "too busy" is [FailureKind.Busy], its "you may not" is
     * [FailureKind.Declined], and without that a client that was sent away for good dials for ever.
     */
    override val kind: FailureKind get() = FailureKind.noConnection
}

/**
 * The protocol hands this to the transport at connect (or ALPN), so the transport builds the protocol's own typed code
 * from the number it read and no caller sees a raw number.
 */
public fun interface CodeDecoder {
    public fun decode(wire: Long): WireCode
}

/** A code with no protocol attached. [name] is `RAW` and the number is in [toString]. */
public class RawCode private constructor(
    override val wire: Long,
    override val kind: FailureKind,
) : WireCode {
    public constructor(wire: Long) : this(wire, FailureKind.noConnection)

    init {
        if (wire !in 0..MAX) throw CodeOutOfRange(wire)
    }

    override val name: String get() = "RAW"

    override fun equals(other: Any?): Boolean = other is RawCode && other.wire == wire

    override fun hashCode(): Int = wire.hashCode()

    override fun toString(): String = describe()

    public companion object {
        /** The largest code any protocol here carries: 2^62 - 1, a QUIC variable-length integer. */
        public const val MAX: Long = (1L shl 62) - 1

        /** The code [wire] as a recording kept it, with the [kind] its protocol gave it. */
        @InternalOutcomeApi
        public fun recorded(
            wire: Long,
            kind: FailureKind,
        ): RawCode = RawCode(wire, kind)
    }
}

/** A [RawCode] outside `0..`[RawCode.MAX]. */
public class CodeOutOfRange(
    public val wire: Long,
) : IllegalArgumentException()

/** The base a protocol's documents write the numbers of its codes in. */
public sealed interface CodeBase {
    /** `1007`, `404`. */
    public object Decimal : CodeBase {
        override fun toString(): String = "CodeBase.Decimal"
    }

    /** `0x8`, `0x105`. */
    public object Hex : CodeBase {
        override fun toString(): String = "CodeBase.Hex"
    }
}

/** The code as logs print it: `NONE`, or `NAME(0x1f)` with the number in the base its protocol writes it in ([WireCode.written]). */
public fun EndCode.describe(): String =
    when (this) {
        EndCode.None -> "NONE"
        is WireCode ->
            when (written) {
                CodeBase.Decimal -> "$name($wire)"
                CodeBase.Hex -> "$name(0x${wire.toString(16)})"
            }
    }

/**
 * A pointer into the specification a rule comes from (`RFC 9114 section 4.1`). Text for people and logs; nothing
 * branches on it.
 */
@JvmInline
public value class SpecRef(
    public val text: String,
) {
    override fun toString(): String = text
}
