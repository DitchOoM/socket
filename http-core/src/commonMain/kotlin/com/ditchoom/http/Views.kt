package com.ditchoom.http

import com.ditchoom.buffer.ReadBuffer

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
