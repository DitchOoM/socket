package com.ditchoom.io.datagram

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.io.InternalIoApi
import kotlin.jvm.JvmInline

/**
 * The network interface a datagram arrived on or is to leave by, as the interface index the system gives it, or [Unknown] where the link
 * does not say (or the sender leaves the choice to the system). Holds a bare `Int`, so a slot costs no object.
 */
@InternalIoApi
@JvmInline
value class Via private constructor(
    @PublishedApi internal val raw: Int,
) {
    /** [known] with the interface when there is one, [unknown] otherwise. Inline: neither lambda is allocated. */
    inline fun <R> fold(
        known: (InterfaceIndex) -> R,
        unknown: () -> R,
    ): R = if (raw == UNKNOWN_RAW) unknown() else known(InterfaceIndex(raw.toLong()))

    override fun toString(): String = fold({ "Via(${it.value})" }, { "Via.Unknown" })

    @InternalIoApi
    companion object {
        @PublishedApi
        internal const val UNKNOWN_RAW: Int = 0

        /** No interface is named (interface indexes start at one). */
        val Unknown: Via = Via(UNKNOWN_RAW)

        @PublishedApi
        internal fun fromRaw(raw: Int): Via = Via(raw)

        /** The interface [index], which is at least one and fits an `Int`. */
        fun of(index: InterfaceIndex): Via {
            if (index.value !in 1..Int.MAX_VALUE) throw OutOfRange(RangedValue.InterfaceIndex, index.value, 1L..Int.MAX_VALUE)
            return Via(index.value.toInt())
        }
    }
}
