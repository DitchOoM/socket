package com.ditchoom.http.h3.client

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.h3.GoAwayId
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.outcome.Value

/** Whether this end found the peer breaking HTTP/3 so that the whole connection is over ([Http3Connection.connectionError]). */
@ExperimentalHttpApi
public sealed interface Http3ConnectionError {
    /** It did not, which says nothing of whether the connection still runs: [Http3Connection.awaitEnd] does. */
    public data object None : Http3ConnectionError

    /** [error], the first one; it carries the code that CONNECTION_CLOSE was sent with. A request asked for after it fails with it. */
    @Value
    public class Raised(
        public val error: Http3StreamException,
    ) : Http3ConnectionError
}

/** Whether the server said that it is going away (GOAWAY, RFC 9114 section 5.2; [Http3Connection.goAway]). */
@ExperimentalHttpApi
public sealed interface Http3GoAway {
    /** It did not: requests are taken. */
    public data object NotReceived : Http3GoAway

    /** It did: a request on stream [firstRefused] or a later one was not processed, and is safe to send again on another connection. Later GOAWAYs only lower it. */
    @Value
    public class Received(
        public val firstRefused: GoAwayId,
    ) : Http3GoAway
}
