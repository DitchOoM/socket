package com.ditchoom.io

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.freeIfNeeded

/**
 * Reads what [this] buffer holds from its position to its limit through a view of its own, and frees the view when the
 * block ends, however it ends. A buffer that more than one reader may read at once (a certificate handed to an app,
 * a token remembered for racing connects) never has its position moved: each reader moves its own view's. Freeing the view
 * gives back the share of a pooled buffer's run it took; for managed and native memory the view owns nothing and freeing
 * it is a no-op.
 */
@InternalIoApi
inline fun <R> ReadBuffer.readView(block: (ReadBuffer) -> R): R {
    val view = slice()
    try {
        return block(view)
    } finally {
        view.freeIfNeeded()
    }
}

/** Writes [this] buffer's remaining bytes into [into]; [this] is not moved and no share of a pooled run outlives the call. */
@InternalIoApi
fun ReadBuffer.copyRemainingTo(into: WriteBuffer) = readView { into.write(it) }
