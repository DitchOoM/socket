package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.socket.quic.SizedEncoder
import kotlin.jvm.JvmInline

/** What an encoder stated of a value's length before encoding it: [exact] bytes, or nothing, so it is counted as encoded. */
@JvmInline
internal value class Stated private constructor(
    @PublishedApi internal val bits: Int,
) {
    inline fun <R> fold(
        exact: (Int) -> R,
        unstated: () -> R,
    ): R = if (bits >= 0) exact(bits) else unstated()

    companion object {
        /** No length stated; a negative one states none either. */
        val Unstated = Stated(-1)

        fun exact(bytes: Int): Stated = if (bytes >= 0) Stated(bytes) else Unstated
    }
}

/** What this encoder states of [value]'s length: read as an Int from a [SizedEncoder], so a stated size costs no object. */
internal fun <T> Encoder<T>.stated(value: T): Stated =
    if (this is SizedEncoder<T>) {
        Stated.exact(encodedBytes(value, EncodeContext.Empty))
    } else {
        when (val wire = wireSize(value, EncodeContext.Empty)) {
            is WireSize.Exact -> Stated.exact(wire.bytes)
            is WireSize.BackPatch -> Stated.Unstated
        }
    }
