package com.ditchoom.io

import com.ditchoom.outcome.Value
import kotlin.time.Duration

/**
 * How long one read or write on a byte stream may wait: [Within] a duration, or [UntilClosed] with liveness left to the
 * transport's idle timeout. A stream carries one as its `readPolicy` and `writePolicy`, so a persistent stream overrides
 * it and no deadline is inherited from a default parameter.
 */
sealed interface Deadline {
    /**
     * Each call waits at most [duration], in all: what arrives meanwhile does not start it again. A read takes what is there however little of
     * its wait is left, and one that ends by its deadline, or is cancelled, loses nothing: the next read goes on where it was. A write on a QUIC stream is the exception: once a part of it is queued, [duration] counts
     * from the last bytes the connection took, so a slow reader that keeps taking does not end it.
     */
    @Value
    class Within(
        val duration: Duration,
    ) : Deadline

    /** Calls never time out; the transport's idle timeout ends a stream nobody is using. */
    data object UntilClosed : Deadline

    /** The bound a call without an explicit one waits: [Duration.INFINITE] for [UntilClosed]. */
    fun toDuration(): Duration =
        when (this) {
            is Within -> duration
            UntilClosed -> Duration.INFINITE
        }
}
