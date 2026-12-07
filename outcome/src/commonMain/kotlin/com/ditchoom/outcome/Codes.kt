package com.ditchoom.outcome

import kotlin.jvm.JvmInline

/**
 * A reset or close code a peer or this side ended a stream or link with. Exactly two shapes: [Tcp], a reset that has no
 * number, and a [WireCode], the number a protocol puts on the wire. A `when` over it needs no `else`.
 */
public sealed interface ResetCode {
    /** The code's name, as the protocol's specification spells it (`CANCEL`, `H3_REQUEST_CANCELLED`, `TCP_RST`). */
    public val name: String

    /** A TCP RST: it carries no number, so there is nothing to put in a [WireCode]. */
    public object Tcp : ResetCode {
        override val name: String get() = "TCP_RST"

        override fun toString(): String = name
    }
}

/**
 * A code the protocol numbers on the wire. Each protocol implements it with its own sealed type, an `Unknown(wire)` leaf
 * included, so a `when` over that type needs no `else` and an off-spec number still has a value.
 */
public interface WireCode : ResetCode {
    /** The number on the wire. */
    public val wire: Long
}

/**
 * The protocol hands this to the transport at connect (or ALPN), so the transport builds the protocol's own typed code
 * from the number it read and no caller sees a raw number.
 */
public fun interface CodeDecoder {
    public fun decode(wire: Long): WireCode
}

/** A code with no protocol attached. [name] is `RAW` and the number is in [toString]. */
public class RawCode(
    override val wire: Long,
) : WireCode {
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
    }
}

/** A [RawCode] outside `0..`[RawCode.MAX]. */
public class CodeOutOfRange(
    public val wire: Long,
) : IllegalArgumentException()

/** The code as logs print it: `TCP_RST`, or `NAME(0x1f)` with the number in hex. */
public fun ResetCode.describe(): String =
    when (this) {
        is ResetCode.Tcp -> name
        is WireCode -> "$name(0x${wire.toString(16)})"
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
