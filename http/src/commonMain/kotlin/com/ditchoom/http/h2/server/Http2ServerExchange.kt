@file:MustUseReturnValues

package com.ditchoom.http.h2.server

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.h2.H2Stream
import com.ditchoom.http.h2.H2StreamCode
import com.ditchoom.http.h2.RequestKind
import com.ditchoom.http.server.ServerExchange
import com.ditchoom.io.ExperimentalIoApi

/**
 * One request of an HTTP/2 server and the answer to it: the [com.ditchoom.http.server.ServerExchange] every HTTP version shares, and what
 * only a stream has. A handler returns the [Responded] its answer gave; RST_STREAM ends both directions (RFC 9113 sections 5.1 and 6.4), so
 * [reset] is here and not on the response body.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
@SubclassOptInRequired(InternalHttpApi::class)
public interface Http2ServerExchange : ServerExchange {
    /** The stream's id on the connection. */
    public val stream: H2Stream

    /** What the request asked for: plain, CONNECT, or an extended CONNECT (RFC 8441) when the server enabled it. */
    public val kind: RequestKind

    /** RST_STREAM([code]) instead of an answer (REFUSED_STREAM tells the client the request was never processed). Never suspends; the first end wins. */
    public fun reset(code: H2StreamCode): Responded

    /**
     * Answers with [head] and leaves the content to the caller: the stream stays open in both directions until it is ended or reset (an
     * extended CONNECT tunnel, RFC 8441). For the library's own tunnel module: a handler answers with [respond].
     */
    @InternalHttpApi
    public suspend fun answerStreaming(head: ResponseHead): StreamedAnswer
}
