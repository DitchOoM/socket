package com.ditchoom.http.h3

import com.ditchoom.buffer.WriteBuffer

/** QPACK's integers and field section prefix written by hand from RFC 9204, for a test to say exactly what a peer sends. */
object HandwrittenQpack {
    /** RFC 9204 §4.1.1: [value] in the low [prefixBits] of a first octet whose other bits are [flags]. */
    fun integer(
        out: WriteBuffer,
        value: Long,
        prefixBits: Int,
        flags: Int = 0,
    ) {
        val max = (1L shl prefixBits) - 1
        if (value < max) {
            out.writeByte((flags.toLong() or value).toByte())
            return
        }
        out.writeByte((flags.toLong() or max).toByte())
        var rest = value - max
        while (rest >= 0x80) {
            out.writeByte((rest and 0x7F or 0x80).toByte())
            rest = rest ushr 7
        }
        out.writeByte(rest.toByte())
    }

    /** RFC 9204 §4.5.1: a section's Required Insert Count and Base, against a table of [capacity]. */
    fun prefix(
        out: WriteBuffer,
        requiredInsertCount: Long,
        base: Long,
        capacity: Long = 4096,
    ) {
        val encoded = if (requiredInsertCount == 0L) 0L else requiredInsertCount % (2 * (capacity / 32)) + 1
        integer(out, encoded, prefixBits = 8)
        if (base >= requiredInsertCount) {
            integer(out, base - requiredInsertCount, prefixBits = 7)
        } else {
            integer(out, requiredInsertCount - base - 1, prefixBits = 7, flags = 0x80)
        }
    }
}
