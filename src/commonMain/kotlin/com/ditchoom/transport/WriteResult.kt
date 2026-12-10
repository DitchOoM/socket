package com.ditchoom.transport

import com.ditchoom.outcome.End
import kotlin.jvm.JvmInline

/** The number of bytes a write or a [writeFully] took. */
@JvmInline
value class BytesWritten(
    val count: Int,
)

/**
 * What one [ByteSink.write] did. A write that took nothing says why: it [TimedOut] with bytes still pending, or the
 * stream [Ended]. "Wrote zero bytes" has no value.
 */
sealed interface WriteResult {
    /** The sink took [count] bytes, at least one; the cursor of the buffer written has moved past them. */
    class Wrote private constructor(
        val count: Int,
    ) : WriteResult {
        companion object {
            /** [Wrote] when [count] is at least one, else [TimedOut] with all [pending] bytes still waiting. */
            fun of(
                count: Int,
                pending: Int,
            ): WriteResult = if (count > 0) Wrote(count) else TimedOut(pending)
        }
    }

    /** The deadline passed with [pending] bytes not taken; the stream is still open. */
    class TimedOut(
        val pending: Int,
    ) : WriteResult

    /** The stream is over, for [end], and takes no more bytes. */
    class Ended(
        val end: End,
    ) : WriteResult
}
