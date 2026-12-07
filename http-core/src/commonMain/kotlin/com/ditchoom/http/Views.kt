package com.ditchoom.http

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.sansio.Fields

/**
 * A view of [buffer] at `[from, to)`, sharing its bytes; [buffer]'s own position and limit are left as they were. One
 * small object per call: the slice.
 */
@InternalHttpApi
@ExperimentalHttpApi
public fun viewOf(
    buffer: ReadBuffer,
    from: Int,
    to: Int,
): ReadBuffer {
    val position = buffer.position()
    val limit = buffer.limit()
    buffer.setLimit(to)
    buffer.position(from)
    val view = buffer.slice()
    buffer.setLimit(limit)
    buffer.position(position)
    return view
}

/** The octets of [buffer] at `[from, to)` as text, one char per octet (ISO-8859-1, lossless); the position is not moved. */
@InternalHttpApi
@ExperimentalHttpApi
public fun latin1Of(
    buffer: ReadBuffer,
    from: Int,
    to: Int,
): String {
    val text = StringBuilder(to - from)
    for (i in from until to) text.append((buffer[i].toInt() and 0xFF).toChar())
    return text.toString()
}

/**
 * Reads the value at [index] of these fields as `[from, to)` of [read]'s buffer, with no slice when the fields are a
 * [FieldList] (its own bytes) and one slice otherwise. The buffer's position and limit must be left as they are.
 */
@InternalHttpApi
@ExperimentalHttpApi
public inline fun <R> Fields.valueBytes(
    index: Int,
    read: (buffer: ReadBuffer, from: Int, to: Int) -> R,
): R {
    if (this is FieldList) {
        val from = valueStart(index)
        return read(arena, from, valueEnd(index))
    }
    val value = value(index)
    return read(value, value.position(), value.limit())
}
