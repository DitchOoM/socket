package com.ditchoom.io

import com.ditchoom.outcome.End
import com.ditchoom.transport.Ended
import kotlin.jvm.JvmInline

/** Counts from one up to this are one shared [WriteResult.Wrote] each. */
private const val SHARED_COUNTS = 512

/** The number of bytes a write or a [writeFully] took. */
@JvmInline
value class BytesWritten(
    val count: Int,
)

/**
 * What one [ByteSink.write] did. A write that took nothing says why: there was [NothingToWrite], it [TimedOut] with
 * bytes still pending, or the stream [Ended]. "Wrote zero bytes" has no value.
 */
sealed interface WriteResult {
    /** The sink took [count] bytes, at least one; the cursor of the buffer written has moved past them. */
    @ConsistentCopyVisibility
    data class Wrote private constructor(
        val count: Int,
    ) : WriteResult {
        companion object {
            /**
             * [Wrote] when [count] is at least one, else [NothingToWrite] when no byte was [pending], else [TimedOut] with
             * all [pending] bytes still waiting. A count of a few hundred bytes or fewer is one shared answer, so the
             * common write allocates nothing.
             */
            fun of(
                count: Int,
                pending: Int,
            ): WriteResult =
                when {
                    count > 0 -> if (count <= SHARED.size) SHARED[count - 1] else Wrote(count)
                    pending > 0 -> TimedOut(pending)
                    else -> NothingToWrite
                }

            private val SHARED = Array(SHARED_COUNTS) { Wrote(it + 1) }
        }
    }

    /** The buffer had no bytes remaining, so nothing was written and nothing waits: neither a write nor a stall. */
    data object NothingToWrite : WriteResult

    /** The deadline passed with [pending] bytes not taken; the stream is still open. */
    data class TimedOut(
        val pending: Int,
    ) : WriteResult

    /** The stream is over, for [end], and takes no more bytes. */
    data class Ended(
        val end: End,
    ) : WriteResult
}
