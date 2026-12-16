package com.ditchoom.sansio

import kotlin.jvm.JvmInline

/** The number of one pass of a loop, or of a session's lane: the first pass is 1, and each pass is one more. */
@ExperimentalSansIoApi
@JvmInline
public value class PassNumber(
    public val value: Long,
) : Comparable<PassNumber> {
    override fun compareTo(other: PassNumber): Int = value.compareTo(other.value)

    override fun toString(): String = value.toString()
}

/**
 * Which pass of a loop or lane made a fact: every fact made on one carries its number, so two facts with the same
 * [Pass.On] were made in the same pass, whatever their times. A fact made anywhere else, such as a caller's coroutine or a
 * platform callback, says [Elsewhere]: by type, never by a number that means "none".
 */
@ExperimentalSansIoApi
public sealed interface Pass {
    /** Made in pass [number] of the lane that made it. */
    public class On internal constructor(
        public val number: PassNumber,
    ) : Pass {
        override fun equals(other: Any?): Boolean = other is On && other.number == number

        override fun hashCode(): Int = number.hashCode()

        override fun toString(): String = "pass $number"
    }

    /** Not made on a loop or lane that counts its passes. */
    public object Elsewhere : Pass {
        override fun toString(): String = "elsewhere"
    }
}

/**
 * The count of passes of one loop or lane. Only that lane's thread calls [began], once at the start of each pass: one plain
 * increment, no atomic, nothing allocated. A fact made on the lane reads [current] and carries it.
 */
@ExperimentalSansIoApi
public class PassCounter {
    private var count = 0L

    /** A pass begins: the lane's thread only. */
    public fun began() {
        count++
    }

    /** The number of the pass in progress, or 0 before the first; what facts made now carry. */
    @PublishedApi
    internal val current: Long get() = count

    override fun toString(): String = "PassCounter($count)"
}
