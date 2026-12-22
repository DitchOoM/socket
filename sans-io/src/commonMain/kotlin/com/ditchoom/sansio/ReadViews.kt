package com.ditchoom.sansio

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.freeIfNeeded

/**
 * Runs [block] on a view of this buffer's remaining bytes (its position and limit stay where they are) and frees the view when the
 * block ends, however it ends. A view of a pooled buffer holds a share of its run: not freed, the buffer never goes back to its pool.
 */
internal inline fun <R> ReadBuffer.viewed(block: (ReadBuffer) -> R): R {
    val view = slice()
    try {
        return block(view)
    } finally {
        view.freeIfNeeded()
    }
}

/** As [viewed], for the [length] bytes at [offset] (absolute). */
internal inline fun <R> ReadBuffer.viewed(
    offset: Int,
    length: Int,
    block: (ReadBuffer) -> R,
): R {
    val view = slice(offset, length)
    try {
        return block(view)
    } finally {
        view.freeIfNeeded()
    }
}

/** Writes this buffer's remaining bytes into [into]; this buffer is not moved and no share of a pooled run outlives the call. */
internal fun ReadBuffer.copyRemainingTo(into: WriteBuffer) = viewed { into.write(it) }
