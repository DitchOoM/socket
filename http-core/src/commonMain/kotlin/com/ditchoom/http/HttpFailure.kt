package com.ditchoom.http

import com.ditchoom.sansio.End
import com.ditchoom.sansio.FailureKind
import com.ditchoom.sansio.Limit

/**
 * Why an HTTP call did not happen, as what the caller may do next. Each leaf is one of sans-io's three groups, so generic
 * code (retry, breakers, metrics) branches on [com.ditchoom.sansio.NotNow] / [com.ditchoom.sansio.Gone] /
 * [com.ditchoom.sansio.NeverThis] and HTTP code on these leaves. A response with any status is a response, never a
 * failure.
 */
@ExperimentalHttpApi
public sealed interface HttpFailure {
    public val kind: FailureKind

    /** Nothing is wrong with the request: the same call can succeed later. */
    public sealed interface NotNow :
        HttpFailure,
        com.ditchoom.sansio.NotNow {
        /**
         * The peer said it did not act on the request (HTTP/2 or HTTP/3 GOAWAY past it, REFUSED_STREAM, or an HTTP/1.1
         * connection that closed before any response byte to a reused connection's request). Safe to send again,
         * whatever the method.
         */
        public object NotProcessed : NotNow {
            override val kind: FailureKind get() = FailureKind.NotProcessed

            override fun toString(): String = "HttpFailure.NotNow.NotProcessed"
        }

        /** No connection or stream had room for it now (pool, concurrent-stream limit). */
        public object Busy : NotNow {
            override val kind: FailureKind get() = FailureKind.Busy

            override fun toString(): String = "HttpFailure.NotNow.Busy"
        }
    }

    /** The connection the call was made on is over, as [end] says: the same call needs a new connection. */
    public sealed interface Gone :
        HttpFailure,
        com.ditchoom.sansio.Gone {
        /** The connection ended before the exchange finished. Repeat only a method that [Method.isIdempotent]. */
        public class Ended(
            override val end: End<*>,
        ) : Gone {
            override val kind: FailureKind get() = FailureKind.Ended

            override fun toString(): String = "HttpFailure.Gone.Ended($end)"
        }
    }

    /** The request cannot succeed as asked: do not repeat it unchanged. */
    public sealed interface NeverThis :
        HttpFailure,
        com.ditchoom.sansio.NeverThis {
        /** The request's head is larger than [which] allows: [asked] where [allowed] is the bound. */
        public class HeadTooLarge(
            public val which: Limit,
            public val asked: Long,
            public val allowed: Long,
        ) : NeverThis {
            override val kind: FailureKind get() = FailureKind.LimitExceeded

            override fun toString(): String = "HttpFailure.NeverThis.HeadTooLarge($which, asked=$asked, allowed=$allowed)"
        }

        /** The connection's version cannot carry the request (a trailer to an HTTP/1.0 peer, CONNECT-UDP over HTTP/1.1). */
        public class Unsupported(
            public val version: HttpVersion,
        ) : NeverThis {
            override val kind: FailureKind get() = FailureKind.Codec

            override fun toString(): String = "HttpFailure.NeverThis.Unsupported($version)"
        }
    }
}
