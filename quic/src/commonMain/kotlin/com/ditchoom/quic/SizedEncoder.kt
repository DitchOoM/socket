package com.ditchoom.quic

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize

/**
 * An [Encoder] that knows each value's encoded length before encoding it, and states it as a plain Int. A send reads
 * [encodedBytes] as a plain Int ([Encoder.wireSize] answers the same through [WireSize.exact]).
 */
interface SizedEncoder<in T> : Encoder<T> {
    /** The bytes [encode] writes for [value]. */
    fun encodedBytes(
        value: T,
        context: EncodeContext,
    ): Int

    override fun wireSize(
        value: T,
        context: EncodeContext,
    ): WireSize = WireSize.exact((encodedBytes(value, context)).bytes)
}
