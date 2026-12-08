package com.ditchoom.sansio.call

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fields
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow

/**
 * The receive half of a typed stream: messages of type [T]. No `Flow` here: a
 * generated surface wraps it (`flow { receiveEach(this) }`); this is the zero-copy pull loop underneath. No outcome
 * of the link is thrown: every way the stream can end is the [End] it returns.
 */
@ExperimentalSansIoApi
public interface ReceiveStream<out T> {
    /**
     * Runs [each] for every message until the stream ends, and answers how it ended. A message is valid only inside
     * [each]; a slow [each] is the backpressure. No allocation per message, with a lambda too
     * (`receiveEach { show(it) }`): a [FlowCollector] lambda is not allocated per call as a suspend lambda's frame is
     * without C2. A handler that suspends allocates its own frame when it does.
     */
    public suspend fun receiveEach(each: FlowCollector<T>): End

    /** Runs [block] on the next message and answers its result, or the [End] the stream ended with. */
    public suspend fun <R> receive(block: suspend (T) -> R): Outcome<R>

    /** Open, then ended for good. */
    public val state: StateFlow<StreamState>
}

/** The send half of a typed stream (client streaming, bidirectional calls). Reserved: no protocol sends on it yet. */
@ExperimentalSansIoApi
public interface SendStream<in T> {
    /** Sends [value]: taken, or not and why. An [End] is for good; after any other failure the stream is still open. */
    public suspend fun send(value: T): Outcome<Unit>

    /** Finishes this side in order, with [trailers] ([Fields.Empty] for none). */
    public suspend fun finish(trailers: Fields): Outcome<Unit>

    /** Open, then ended for good. */
    public val state: StateFlow<StreamState>
}

/** A stream is open, or ended for good with an [End]. */
@ExperimentalSansIoApi
public sealed interface StreamState {
    public object Open : StreamState {
        override fun toString(): String = "StreamState.Open"
    }

    public class Ended(
        public val end: End,
    ) : StreamState {
        override fun toString(): String = "StreamState.Ended($end)"
    }
}
