package com.ditchoom.http

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.outcome.End
import com.ditchoom.sansio.ChainedBytes
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Kept
import com.ditchoom.sansio.Put

/**
 * A response head as a connection read it, over bytes it owns: valid only inside the [ResponseEvents.head] call that
 * lent it. Each version's machine implements it (HTTP/1.1 adds its framing and persistence).
 */
@ExperimentalHttpApi
public interface ReceivedHead {
    public val status: Status

    public val version: HttpVersion

    /** The fields, in order, pseudo-fields excluded; values are views of the bytes read. */
    public val fields: NamedFields

    /** A copy that outlives the call: values copied into one arena from [factory]. */
    public fun toHead(factory: BufferFactory): ResponseHead
}

/**
 * What a client connection hands up for one exchange, on the lane, whatever the version. Implemented by the call layer.
 * Calls arrive in order: [head] for each interim (1xx) response and then the final one, [piece] for each run of the
 * final response's content, [ended] once, last. [H] is the head type the version lends: a consumer of
 * `ResponseEvents<ReceivedHead>` serves every version.
 */
@ExperimentalHttpApi
public interface ResponseEvents<in H : ReceivedHead> {
    /** A response head, interim or final; valid only inside this call (`toHead` copies it). */
    public fun head(response: H)

    /**
     * Content of the final response, kept without a copy. Release it once done, on any thread: held pieces count against
     * the link's bound, and where the version has flow control (HTTP/2) the piece's credit goes back when it is released,
     * so holding pieces slows this exchange's sender and no other.
     */
    public fun piece(content: Kept)

    /**
     * The exchange is over, with how: [End.PeerFinished] when the response was read whole, with its [trailers]
     * ([Fields.Empty] for none, or for any other end; valid only inside this call), [End.PeerReset] when the peer reset
     * it, [End.WeReset] when this side cancelled it, [End.Broke] when the bytes or the link broke it. Each version
     * documents its codes.
     */
    public fun ended(
        end: End,
        trailers: Fields,
    )
}

/**
 * The request content, pulled when the connection can write it. Implemented by the call layer, whose operations record
 * the sealed pieces a caller encoded; the machine asks for them only on its lane, in its own `onFlush`.
 */
@ExperimentalHttpApi
public fun interface RequestContent {
    /** Offer what is ready to [out]: pieces in order, then `finish` once. Offer nothing when nothing is ready. */
    public fun writeTo(out: ContentOutlet)

    public companion object {
        /** No content: the request's own fields say so (no Transfer-Encoding, no Content-Length above zero). */
        public val None: RequestContent = RequestContent { }
    }
}

/** Where [RequestContent.writeTo] offers the content. The connection frames it as its version does. */
@ExperimentalHttpApi
public interface ContentOutlet {
    /**
     * Takes the sealed bytes [piece], position to limit. [Put.Taken] passes them to the connection; [Put.Full] changes
     * nothing: offer the same piece again on the next call.
     *
     * @throws ContentLengthMismatch when the pieces pass the request's Content-Length.
     */
    public fun piece(piece: ChainedBytes): Put

    /**
     * Ends the content, with [trailers] after it ([Fields.Empty] for none). [Put.Full]: call again on the next call.
     *
     * @throws ContentLengthMismatch when fewer bytes than the request's Content-Length were offered.
     */
    public fun finish(trailers: Fields): Put
}

/** The content offered passes, or falls short of, the request's Content-Length: [declared] bytes, [offered] offered. */
@ExperimentalHttpApi
public class ContentLengthMismatch(
    public val declared: Long,
    public val offered: Long,
) : IllegalStateException() {
    override fun toString(): String = "ContentLengthMismatch(declared=$declared, offered=$offered)"
}
