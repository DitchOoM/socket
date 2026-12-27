package com.ditchoom.http

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Put

/**
 * A response head as a connection read it, over bytes it owns: valid only inside the [ResponseEvents.head] call that
 * lent it. Each version's machine implements it (HTTP/1.1 adds its framing and persistence).
 */
@ExperimentalHttpApi
@SubclassOptInRequired(InternalHttpApi::class)
public interface ReceivedHead {
    public val status: Status

    public val version: HttpVersion

    /** The fields, in order, pseudo-fields excluded; values are views of the bytes read. */
    public val fields: NamedFields

    /**
     * A copy that outlives the call: values copied into one arena from [factory]. Give `BufferFactory.managed()`, and nobody has to free it; an
     * arena from a pool stays out of the pool for as long as the copy lives, and is the caller's to give back.
     */
    public fun toHead(factory: BufferFactory): ResponseHead
}

/**
 * What a client connection hands up for one exchange, on the lane, whatever the version. Implemented by the call layer.
 * Calls arrive in order: [head] for each interim (1xx) response and then the final one, [piece] for each run of the
 * final response's content, [ended] once, last. [H] is the head type the version lends: a consumer of
 * `ResponseEvents<ReceivedHead>` serves every version.
 *
 * A protocol author or a test kit on top of this library implements this interface (a protocol that takes over the connection after a response), so it is open to implementers with no opt-in; a member added later has a default body.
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
    public fun piece(content: ByteSegments)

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
 * Whether a final response with status [code] answers "no" to the request content still being sent: an error status (4xx, 5xx).
 * A client that reads one while its content is going out stops sending it (RFC 9112 §9.5, RFC 9113 §8.1, RFC 9114 §4.1) and keeps
 * reading the response. A 2xx or 3xx head ends nothing: the exchange is full duplex and the content goes on. One rule for every
 * version's machine and for the call layers above them.
 */
@InternalHttpApi
public fun stopsRequestContent(code: Int): Boolean = code >= 400

/**
 * The content of one message, a request's or a response's, pulled when the connection can write it, framed as its version does
 * (HTTP/1.1: by the head's Content-Length, chunked, or for an HTTP/1.0 client with neither by closing the connection; HTTP/2:
 * DATA frames, then END_STREAM). Implemented by the call layer for a request, whose operations record the sealed pieces a caller
 * encoded, and by the server's handler for a response; the machine asks for the pieces only on its lane, in its own `onFlush`.
 */
@ExperimentalHttpApi
public fun interface MessageContent {
    /** Offer what is ready to [out]: pieces in order, then `finish` once. Offer nothing when nothing is ready. */
    public fun writeTo(out: ContentOutlet)

    /**
     * The connection wrote [bytes] more of what it took of this content into its output: a piece it holds back for a window is not written
     * yet. Told on the machine's lane inside its `onFlush`. Written is not gone: what the link took is the link's to say.
     */
    @InternalHttpApi
    public fun wrote(bytes: Int) {}

    /**
     * The stream this content was written to left the connection before [writeTo] finished it: the peer reset it after answering whole,
     * the connection ended, this side reset it, or a piece passed the declared length. Told on the machine's lane, at most once, and
     * never after the content's own `finish` was taken. Everything the content lent to the connection and the connection did not take is
     * its writer's again (closed), and the writer's next write fails with [end]. Shared by the family's own modules ([InternalHttpApi]);
     * a content that lends nothing needs nothing here.
     */
    @InternalHttpApi
    public fun gone(end: End) {}

    public companion object {
        /** No content: the head's own fields say so (no Transfer-Encoding, no Content-Length above zero), or the response has none (HEAD, 204, 304). */
        public val None: MessageContent = MessageContent { }
    }
}

/** Where [MessageContent.writeTo] offers the content. The connection frames it as its version does. */
@ExperimentalHttpApi
@SubclassOptInRequired(InternalHttpApi::class)
public interface ContentOutlet {
    /**
     * Takes the sealed bytes [piece], position to limit. [Put.Taken] passes them to the connection; [Put.Full] changes
     * nothing: offer the same piece again on the next call.
     *
     * @throws ContentLengthMismatch when the pieces pass the request's Content-Length.
     */
    public fun piece(piece: ByteSegments): Put

    /**
     * Ends the content, with [trailers] after it ([Fields.Empty] for none). [Put.Full]: call again on the next call.
     *
     * @throws ContentLengthMismatch when fewer bytes than the request's Content-Length were offered.
     */
    public fun finish(trailers: Fields): Put
}

/**
 * The content offered does not fit what the request's Content-Length said: [Passed] or [Short] of the [Counted] declaration, or the
 * declaration itself is [Unreadable]. Each carries only what is known.
 */
@ExperimentalHttpApi
public sealed class ContentLengthMismatch : IllegalStateException() {
    /** A declaration that counts bytes: [declared] of them, and [offered] were offered. */
    public sealed class Counted(
        public val declared: Long,
        public val offered: Long,
    ) : ContentLengthMismatch()

    /** More content than the Content-Length declared: [offered] passes [declared]. */
    public class Passed(
        declared: Long,
        offered: Long,
    ) : Counted(declared, offered) {
        override fun toString(): String = "ContentLengthMismatch.Passed(declared=$declared, offered=$offered)"
    }

    /** Less content than the Content-Length declared: [offered] falls short of [declared]. */
    public class Short(
        declared: Long,
        offered: Long,
    ) : Counted(declared, offered) {
        override fun toString(): String = "ContentLengthMismatch.Short(declared=$declared, offered=$offered)"
    }

    /** The Content-Length is not a count, or its values disagree: there is no declared length to compare with. */
    public class Unreadable : ContentLengthMismatch() {
        override fun toString(): String = "ContentLengthMismatch.Unreadable"
    }

    public companion object {
        /** [Passed] when [offered] is above [declared], else [Short]. */
        public fun of(
            declared: Long,
            offered: Long,
        ): Counted = if (offered > declared) Passed(declared, offered) else Short(declared, offered)
    }
}
