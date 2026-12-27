package com.ditchoom.http

import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Fields

/**
 * One request's content and the exchange's end, in order: [piece] for each run of content, [contentEnded] once, then
 * [ended] once, last. What a server machine of any HTTP version hands a request to; the counterpart of [ResponseEvents],
 * which a client machine hands a response to.
 */
@ExperimentalHttpApi
@SubclassOptInRequired(InternalHttpApi::class)
public interface RequestEvents {
    /** Content of the request, kept without a copy. Release it once done; held pieces count against the link's bound. */
    public fun piece(content: ByteSegments)

    /**
     * The request content is over: [End.PeerFinished] when read whole (at once for a request without content), with its
     * [trailers] ([Fields.Empty] for none, or for any other end; valid only inside this call); [End.WeFinished] when
     * this side stopped reading it (the connection closed after the response); a failure or the link's end otherwise.
     */
    public fun contentEnded(
        end: End,
        trailers: Fields,
    )

    /**
     * The exchange is over: `End.WeFinished` once its response was written whole (a switch of protocols included) and
     * its content ended; otherwise the connection's verdict when it ended first.
     */
    public fun ended(end: End)
}
