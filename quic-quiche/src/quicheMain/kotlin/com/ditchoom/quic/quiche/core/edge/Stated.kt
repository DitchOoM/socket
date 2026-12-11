package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.quic.SizedEncoder
import kotlin.jvm.JvmInline

/**
 * What an encoder stated of a value's length before encoding it: [exact] bytes, or nothing, so it is counted as encoded.
 * One Int: zero states nothing, any other value is the length plus one.
 */
@JvmInline
internal value class Stated private constructor(
    @PublishedApi internal val bits: Int,
) {
    inline fun <R> fold(
        exact: (Int) -> R,
        unstated: () -> R,
    ): R = if (bits > 0) exact(bits - 1) else unstated()

    companion object {
        val Unstated = Stated(0)

        /** [bytes] stated; a negative length states nothing, and so does the largest Int, whose plus one wraps negative. */
        fun exact(bytes: Int): Stated = if (bytes >= 0) Stated(bytes + 1) else Unstated
    }
}

/** What this encoder states of [value]'s length: read as an Int from a [SizedEncoder], so a stated size costs no object. */
internal fun <T> Encoder<T>.stated(value: T): Stated =
    if (this is SizedEncoder<T>) {
        Stated.exact(encodedBytes(value, EncodeContext.Empty))
    } else {
        wireSize(value, EncodeContext.Empty).fold(
            exact = { wire -> Stated.exact(wire.toIntOrThrow()) },
            atLeast = { _, _ -> Stated.Unstated },
            atMost = { _, _ -> Stated.Unstated },
            between = { _, _, _ -> Stated.Unstated },
        )
    }
