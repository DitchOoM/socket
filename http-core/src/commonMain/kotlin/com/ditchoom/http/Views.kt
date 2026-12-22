package com.ditchoom.http

import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.ViewWrapper
import com.ditchoom.buffer.unwrapFully
import com.ditchoom.sansio.Fields

/**
 * A view of [buffer] at `[from, to)`, sharing its bytes; [buffer]'s own position and limit are left as they were. One
 * small object per call: the slice. It is a slice of the storage itself, never of a pool's handle: a view of the handle holds a
 * share of its run until freed, and nobody frees these (a field's value read, a request target), so it would hold the run out of
 * its pool for good. Like every view, it is valid while [buffer] is. A buffer that is lent gives its own slice, which is refused once the
 * lending is over; it holds no share either.
 */
@OptIn(InternalBufferApi::class)
@InternalHttpApi
@ExperimentalHttpApi
public fun viewOf(
    buffer: ReadBuffer,
    from: Int,
    to: Int,
): ReadBuffer = if (buffer is ViewWrapper) buffer.slice(from, to - from) else buffer.unwrapFully().slice(from, to - from)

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
