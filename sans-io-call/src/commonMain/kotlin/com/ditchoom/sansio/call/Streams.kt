package com.ditchoom.sansio.call

import com.ditchoom.sansio.End
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Failure
import com.ditchoom.sansio.Fields
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow

/**
 * The receive half of a typed stream: messages of type [T], ends in the protocol's codes [C]. No `Flow` here: a
 * generated surface wraps it (`flow { receiveEach(this) }`); this is the zero-copy pull loop underneath. No outcome
 * of the link is thrown: every way the stream can end is the [End] it returns.
 */
@ExperimentalSansIoApi
public interface ReceiveStream<out T, out C> {
    /**
     * Runs [each] for every message until the stream ends, and answers how it ended. A message is valid only inside
     * [each]; a slow [each] is the backpressure. No allocation per message, with a lambda too
     * (`receiveEach { show(it) }`): a [FlowCollector] lambda is not allocated per call as a suspend lambda's frame is
     * without C2. A handler that suspends allocates its own frame when it does.
     */
    public suspend fun receiveEach(each: FlowCollector<T>): End<C>

    /** Runs [block] on the next message and answers its result, or how the stream ended. */
    public suspend fun <R> receive(block: suspend (T) -> R): Received<R, C>

    /** Open, then ended for good. */
    public val state: StateFlow<StreamState<C>>
}

/** The send half of a typed stream (client streaming, bidirectional calls). Reserved: no protocol sends on it yet. */
@ExperimentalSansIoApi
public interface SendStream<in T, out C> {
    /** Sends [value]: taken, or not sent and why. */
    public suspend fun send(value: T): Sent<C>

    /** Finishes this side in order, with [trailers] ([Fields.Empty] for none). */
    public suspend fun finish(trailers: Fields): Sent<C>

    /** Open, then ended for good. */
    public val state: StateFlow<StreamState<C>>
}

/** A stream is open, or ended for good with an [End] in codes [C]. */
@ExperimentalSansIoApi
public sealed interface StreamState<out C> {
    public object Open : StreamState<Nothing> {
        override fun toString(): String = "StreamState.Open"
    }

    public class Ended<out C>(
        public val end: End<C>,
    ) : StreamState<C> {
        override fun toString(): String = "StreamState.Ended($end)"
    }
}

/**
 * What one [ReceiveStream.receive] got: the block's result, or how the stream ended. A [Value] is one small holder per
 * receive (16 B on the JVM without escape analysis, `CallAllocationTest`); [ReceiveStream.receiveEach] allocates none.
 */
@ExperimentalSansIoApi
public sealed interface Received<out R, out C> {
    public class Value<out R>(
        public val value: R,
    ) : Received<R, Nothing> {
        override fun toString(): String = "Received.Value($value)"
    }

    public class Ended<out C>(
        public val end: End<C>,
    ) : Received<Nothing, C> {
        override fun toString(): String = "Received.Ended($end)"
    }
}

/**
 * What one [SendStream.send] did. [Taken] is the common answer and allocates nothing. Not sent comes three ways,
 * the same three a [com.ditchoom.sansio.Failure] has: try later, never as asked, or the stream is over.
 */
@ExperimentalSansIoApi
public sealed interface Sent<out C> {
    /** The stream took it. */
    public object Taken : Sent<Nothing> {
        override fun toString(): String = "Sent.Taken"
    }

    /** Not sent. */
    public sealed interface NotSent<out C> : Sent<C> {
        /** Still open: a bound of the write policy passed first. */
        public class Later(
            public val failure: Failure.Unavailable,
        ) : NotSent<Nothing> {
            override fun toString(): String = "Sent.NotSent.Later($failure)"
        }

        /** Still open: this value can never go as it is (too large, say). */
        public class Never(
            public val failure: Failure.Rejected,
        ) : NotSent<Nothing> {
            override fun toString(): String = "Sent.NotSent.Never($failure)"
        }

        /** The stream is over; every later send answers the same. */
        public class Ended<out C>(
            public val end: End<C>,
        ) : NotSent<C> {
            override fun toString(): String = "Sent.NotSent.Ended($end)"
        }
    }
}
