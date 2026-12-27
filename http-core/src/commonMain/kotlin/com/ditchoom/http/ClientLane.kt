package com.ditchoom.http

/** Whether a client connection started an exchange. */
@ExperimentalHttpApi
public sealed interface LaneStart {
    /** The exchange is the connection's now: its request goes out as the connection can write it. */
    public object Started : LaneStart

    /** The connection carries no more exchanges now (HTTP/1.1: one is in flight; HTTP/2 and HTTP/3: every stream the peer allows is running). */
    public object Busy : LaneStart

    /** The connection takes no more requests: it is closing, closed or failed. */
    public object Closed : LaneStart
}

/**
 * What every version's client connection offers the call layer, whatever the version: start one exchange, its response to [ResponseEvents].
 * HTTP/1.1 and HTTP/2 implement it on their sans-io clients, HTTP/3 over its QUIC connection; the pool, redirects and deadlines above it
 * (`:http`) are written once against this. A version module implements it and runs `HttpClientContract`; the build fails for one that does not.
 */
@ExperimentalHttpApi
@SubclassOptInRequired(InternalHttpApi::class)
public interface ClientLane {
    /** The version this connection speaks. */
    public val version: HttpVersion

    /**
     * Begins an exchange of [request] with [content] ([MessageContent.None] for none); [events] hear the interim heads, the final head, the
     * content as kept pieces and the end, in that order. Nothing is called back unless the answer is [LaneStart.Started].
     */
    public fun start(
        request: RequestHead,
        content: MessageContent,
        events: ResponseEvents<ReceivedHead>,
    ): LaneStart
}
