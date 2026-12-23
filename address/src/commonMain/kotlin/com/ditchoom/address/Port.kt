package com.ditchoom.address

import com.ditchoom.outcome.Value
import kotlin.jvm.JvmInline

/** A port to dial or to bind: 1 to 65535. Port 0 is not a port: binding "any port" is [LocalPort.Ephemeral]. */
@JvmInline
public value class Port(
    public val number: Int,
) {
    init {
        if (number !in MIN..MAX) throw PortOutOfRange(number)
    }

    override fun toString(): String = number.toString()

    public companion object {
        /** The lowest port. */
        public const val MIN: Int = 1

        /** The highest port. */
        public const val MAX: Int = 65535

        /** Text a user typed or a file held: never throws. */
        public fun parse(text: String): PortParse {
            if (text.isEmpty() || text.any { it !in '0'..'9' }) return PortParse.Invalid(text, PortProblem.NotDecimal)
            val significant = text.trimStart('0')
            return when {
                significant.isEmpty() -> PortParse.Invalid(text, PortProblem.Zero)
                significant.length > MAX_DIGITS || significant.toInt() > MAX -> PortParse.Invalid(text, PortProblem.AboveMax)
                else -> PortParse.Parsed(Port(significant.toInt()))
            }
        }

        private const val MAX_DIGITS = 5
    }
}

/** The local port of a bind. */
public sealed interface LocalPort {
    /** The system picks a free port; the bound listener or channel reports which as a [Port]. */
    public data object Ephemeral : LocalPort {
        override fun toString(): String = "ephemeral"
    }

    /** Exactly this port. */
    @Value
    public class At(
        public val port: Port,
    ) : LocalPort {
        override fun toString(): String = port.toString()
    }
}

/** What [Port.parse] made of a text. */
public sealed interface PortParse {
    /** The text is the port [port]. */
    @Value
    public class Parsed(
        public val port: Port,
    ) : PortParse

    /** The text is no port, for [problem]. */
    @Value
    public class Invalid(
        public val text: String,
        public val problem: PortProblem,
    ) : PortParse
}

/** Why a text is no port. */
public enum class PortProblem {
    /** Empty, or not only the digits 0 to 9. */
    NotDecimal,

    /** Port 0 names no port: a bind that lets the system pick is [LocalPort.Ephemeral]. */
    Zero,

    /** Above 65535. */
    AboveMax,
}

/** A port written in code that is not 1 to 65535: `Port(0)`, `Port(70000)`. */
public data class PortOutOfRange(
    public val number: Int,
) : IllegalArgumentException("a port is ${Port.MIN} to ${Port.MAX}: $number")

/**
 * How many unaccepted connections the system queues for a TCP listener. What becomes of a client that finds the queue full is the system's:
 * Linux lets it wait, macOS and Windows reset it. Network.framework (Apple's native targets) has no queue of its own, so the listener
 * keeps one of this length there, and closes a client past it.
 */
public sealed interface Backlog {
    /** The system's own default. */
    public data object OsDefault : Backlog

    /** At most [connections] queued; at least 1. */
    @Value
    public class AtMost private constructor(
        public val connections: Int,
    ) : Backlog {
        /** What [of] made: the backlog, or the refusal of a count below one. */
        public sealed interface Made {
            /** [backlog] is the backlog asked for. */
            @Value
            public class Ok(
                public val backlog: AtMost,
            ) : Made

            /** The count was below 1; [given] is what was asked for. [OsDefault] is the system's own backlog. */
            @Value
            public class BelowOne(
                public val given: Int,
            ) : Made
        }

        override fun equals(other: Any?): Boolean = other is AtMost && other.connections == connections

        override fun hashCode(): Int = connections

        override fun toString(): String = "AtMost($connections)"

        public companion object {
            /** The backlog of [connections], or [Made.BelowOne]. */
            public fun of(connections: Int): Made = if (connections >= 1) Made.Ok(AtMost(connections)) else Made.BelowOne(connections)
        }
    }
}

/** A backlog written in code that is below 1. */
public data class BacklogOutOfRange(
    public val connections: Int,
) : IllegalArgumentException("a backlog is at least 1: $connections")
