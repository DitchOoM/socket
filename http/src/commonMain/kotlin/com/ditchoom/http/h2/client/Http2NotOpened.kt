package com.ditchoom.http.h2.client

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.transport.ScopeEnded

/**
 * Why `connectHttp2` made no connection. HTTP/2 here runs over a transport of somebody else (any `Transport`), so what the transport answered when
 * it made no link is named by its own type, [NoTransport]; the other two are the HTTP/2 connection's own: the [OwnerEnded] it was to belong to, and the
 * [ConnectionEnded] it came to before its preface was out. Nothing of a request was sent.
 */
@ExperimentalHttpApi
@OptIn(ProtocolAuthor::class)
public sealed interface Http2NotOpened : Failure {
    /** The transport made no link, for [why]: what it answered, whatever type that is (a `NotOpened` for a dial of this library's). */
    @Value
    public class NoTransport(
        public val why: Failure,
    ) : Http2NotOpened {
        override val kind: FailureKind get() = why.kind

        override fun equals(other: Any?): Boolean = other is NoTransport && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Failure/Http2NotOpened/NoTransport(why=$why)"
    }

    /** The owner the connection was to belong to was ending or ended, [by]. */
    @Value
    public class OwnerEnded(
        public val by: ScopeEnd,
    ) : Http2NotOpened {
        override val kind: FailureKind get() = FailureKind.stopped

        override fun equals(other: Any?): Boolean = other is OwnerEnded && other.by == by

        override fun hashCode(): Int = by.hashCode()

        override fun toString(): String = "Failure/Http2NotOpened/OwnerEnded(by=$by)"
    }

    /** The link came up and ended with [end] before the connection was ready. */
    @Value
    public class ConnectionEnded(
        public val end: End,
    ) : Http2NotOpened {
        override val kind: FailureKind get() = end.kind

        override fun equals(other: Any?): Boolean = other is ConnectionEnded && other.end == end

        override fun hashCode(): Int = end.hashCode()

        override fun toString(): String = "Failure/Http2NotOpened/ConnectionEnded(end=$end)"
    }
}

/** The one place what a transport, an owner or a link answered an HTTP/2 connection that was not made becomes its name. */
internal fun http2NotOpened(failure: Failure): Http2NotOpened =
    when (failure) {
        is Http2NotOpened -> failure
        is End -> Http2NotOpened.ConnectionEnded(failure)
        is ScopeEnded -> Http2NotOpened.OwnerEnded(failure.by)
        // What the transport answered is its own: any failure it names.
        else -> Http2NotOpened.NoTransport(failure)
    }

/** What the layers below answered, as they said it: the transport's failure, the owner's end or the link's end. */
internal fun Http2NotOpened.raw(): Failure =
    when (this) {
        is Http2NotOpened.NoTransport -> why
        is Http2NotOpened.OwnerEnded -> ScopeEnded(by)
        is Http2NotOpened.ConnectionEnded -> end
    }
