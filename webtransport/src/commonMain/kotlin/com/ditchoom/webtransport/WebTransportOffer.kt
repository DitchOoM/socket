@file:MustUseReturnValues

package com.ditchoom.webtransport

import com.ditchoom.http.Authority
import com.ditchoom.http.Status
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.IoDsl
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fields
import com.ditchoom.transport.InternalSocketApi

/** Whether a client's request named the page it came from. A browser always says it, and a server that serves browsers checks it. */
@ExperimentalIoApi
sealed interface WebTransportOrigin {
    /** The client named none: it is no browser. */
    data object Absent : WebTransportOrigin

    /** The page's origin, `https://app.example`, as the client sent it. */
    @Value
    class Present(
        val value: String,
    ) : WebTransportOrigin
}

/** What a server says as it accepts a session. */
@ExperimentalIoApi
@OptIn(ExperimentalSansIoApi::class)
@Value
class WebTransportAnswer private constructor(
    /** The protocol chosen from the client's offer (`WT-Protocol`). */
    val protocol: WebTransportProtocol,
    /** Extra response fields. */
    val headers: Fields,
) {
    /** This answer choosing [name], one of [WebTransportOffer.offeredProtocols]. */
    fun withProtocol(name: String): WebTransportAnswer = WebTransportAnswer(WebTransportProtocol.Chosen(name), headers)

    /** This answer with [headers] as its extra response fields. */
    fun withHeaders(headers: Fields): WebTransportAnswer = WebTransportAnswer(protocol, headers)

    companion object {
        /** No protocol, no extra fields. */
        val Default: WebTransportAnswer = WebTransportAnswer(WebTransportProtocol.None, Fields.Empty)
    }
}

/**
 * A client's request for a session, as a server is offered it. It is answered once, with [accept] or [refuse]; a handler that returns
 * without an answer refused it with 404, and one that threw before its answer with 500.
 *
 * ```kotlin skip="echo is the app's own"
 * listener.serveWebTransport { offer ->
 *     if (offer.path == "/chat") offer.accept { acceptEach { it.echo() } } else offer.refuse(Status.NotFound)
 * }
 * ```
 */
@OptIn(ExperimentalSansIoApi::class)
@ExperimentalIoApi
@SubclassOptInRequired(InternalSocketApi::class)
interface WebTransportOffer {
    /** The host the session is asked for. */
    val authority: Authority

    /** The resource the session is asked for: the URL's path and query. */
    val path: String

    /** The page that asked. */
    val origin: WebTransportOrigin

    /** The application protocols the client offers, in its preference order; empty when it offered none. */
    val offeredProtocols: List<String>

    /** The request's other fields. */
    val headers: Fields

    /**
     * Accepts the session with [answer] and runs [block] on it; the session is closed when [block] ends: after a return as
     * [WebTransportSession.close] does it, once what [block] finished has arrived. Answers the block's value, or, as a [WebTransportRejected] with
     * a [WebTransportFailure.Offer], why no session ran. What [block] throws ends the session at once and goes on to the caller. How the session
     * ended is [WebTransportSession.awaitEnd]'s, or its `close`'s, to say in [block].
     */
    suspend fun <R> accept(
        answer: WebTransportAnswer = WebTransportAnswer.Default,
        block: @IoDsl suspend WebTransportServerSession.() -> R,
    ): Outcome<R, Failure>

    /** Refuses the session with [status], a 4xx or 5xx: done, or, as a [WebTransportRejected] with a [WebTransportFailure.Offer], why the client was not told. */
    suspend fun refuse(status: Status = Status.NotFound): Outcome<Unit, Failure>
}
