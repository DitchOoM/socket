@file:OptIn(InternalHttpApi::class)

package com.ditchoom.http.h1

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.HttpLimit
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.RequestEvents
import com.ditchoom.http.Status
import com.ditchoom.http.positiveWait
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.End
import com.ditchoom.sansio.LimitOutOfRange
import kotlin.jvm.JvmInline
import kotlin.time.Duration.Companion.seconds

/**
 * Where an HTTP/1.1 server connection hands each request it reads, on the lane: the machine side of the raw
 * `suspend (Request) -> Response` seam. Implemented by the call layer.
 */
@ExperimentalHttpApi
public fun interface Requests {
    /**
     * A request head was read: [request] is valid only inside this call (`toHead` copies it). Answer where its content
     * and end go. [exchange] names it to [H1Server.respond]; responding inside this call is allowed.
     */
    public fun request(
        request: ReceivedRequest,
        exchange: H1Exchange,
    ): RequestEvents
}

/** One request on an HTTP/1.1 server connection: its place in the connection's order, counted from zero. */
@ExperimentalHttpApi
@JvmInline
public value class H1Exchange internal constructor(
    public val sequence: Long,
) {
    override fun toString(): String = "H1Exchange($sequence)"
}

/** Whether an HTTP/1.1 server connection took a response. An open set. */
@ExperimentalHttpApi
@JvmInline
public value class Answered private constructor(
    public val raw: Int,
) {
    override fun toString(): String = if (this == Taken) "Answered.Taken" else "Answered.Closed"

    public companion object {
        /** The response is the exchange's: it goes out once every earlier response has (RFC 9112 §9.3.2). */
        public val Taken: Answered = Answered(0)

        /**
         * The connection writes no more responses: it ended, failed, switched protocols, closed after an earlier
         * response, or answered this request itself with an error status.
         */
        public val Closed: Answered = Answered(1)
    }
}

/**
 * The settings of one HTTP/1.1 server connection. Built from [Default] with one `with…` per field, each returning a new
 * value. A wait of [Deadline.UntilClosed] never ends (liveness is then the
 * transport's); a wait that passes is an [End.Lost] whose [H1Loss] names what was late.
 */
@ExperimentalHttpApi
public class H1ServerSettings private constructor(
    /** The bounds on each request head and trailer section read. */
    public val headLimits: HeadLimits,
    /**
     * The requests read and not yet answered whole, at most (pipelining, RFC 9112 §9.3.2). A request past it is not
     * read: the connection closes after answering the ones before it, which the client retries.
     */
    public val maxInFlight: Int,
    /**
     * How long a request head may take from its first byte to its empty line (a slow head, the slowloris shape): past
     * it the request is answered 408 and the connection closes, verdict [H1Loss.Head].
     */
    public val headWait: Deadline,
    /**
     * How long the connection may sit with no request and no response owed (keep-alive, RFC 9112 §9.5): past it the
     * connection finishes in order. Not a failure: the verdict is the link's end. Once the server ended a connection,
     * the client's end is awaited this long at most; past it the connection is reset.
     */
    public val idleWait: Deadline,
    /**
     * How long request content may go without a byte arriving while it is owed: past it the request is answered 408
     * (when it has no answer yet) and the connection closes, verdict [H1Loss.Content] (or [H1Loss.Chunked]).
     * Content a handler holds back (by keeping its pieces) counts as not arriving.
     */
    public val contentWait: Deadline,
) {
    public fun withHeadLimits(limits: HeadLimits): H1ServerSettings = H1ServerSettings(limits, maxInFlight, headWait, idleWait, contentWait)

    /** @throws LimitOutOfRange when [requests] is less than one. */
    public fun withMaxInFlight(requests: Int): H1ServerSettings {
        if (requests < 1) throw LimitOutOfRange(HttpLimit.InFlightRequests, requests.toLong())
        return H1ServerSettings(headLimits, requests, headWait, idleWait, contentWait)
    }

    /** @throws WaitOutOfRange when [wait] is a [Deadline.Within] that is not above zero. */
    public fun withHeadWait(wait: Deadline): H1ServerSettings =
        H1ServerSettings(headLimits, maxInFlight, positiveWait(wait), idleWait, contentWait)

    /** @throws WaitOutOfRange when [wait] is a [Deadline.Within] that is not above zero. */
    public fun withIdleWait(wait: Deadline): H1ServerSettings =
        H1ServerSettings(headLimits, maxInFlight, headWait, positiveWait(wait), contentWait)

    /** @throws WaitOutOfRange when [wait] is a [Deadline.Within] that is not above zero. */
    public fun withContentWait(wait: Deadline): H1ServerSettings =
        H1ServerSettings(headLimits, maxInFlight, headWait, idleWait, positiveWait(wait))

    override fun toString(): String =
        "H1ServerSettings($headLimits, maxInFlight=$maxInFlight, headWait=$headWait, idleWait=$idleWait, contentWait=$contentWait)"

    public companion object {
        /** [HeadLimits.Default]; 16 requests in flight; 30 s for a head, 60 s idle, 60 s between content bytes. */
        public val Default: H1ServerSettings =
            H1ServerSettings(
                HeadLimits.Default,
                16,
                Deadline.Within(30.seconds),
                Deadline.Within(60.seconds),
                Deadline.Within(60.seconds),
            )
    }
}

/** [H1Server.respond] or [H1Server.switchTo] was given an exchange already answered. */
@ExperimentalHttpApi
public class AlreadyAnswered(
    public val exchange: H1Exchange,
) : IllegalStateException() {
    override fun toString(): String = "AlreadyAnswered($exchange)"
}

/** [H1Server.respond] or [H1Server.switchTo] was given an exchange this connection never read. */
@ExperimentalHttpApi
public class UnknownExchange(
    public val exchange: H1Exchange,
) : IllegalArgumentException() {
    override fun toString(): String = "UnknownExchange($exchange)"
}

/**
 * [H1Server.respond] was given an interim (1xx) status: 100 Continue is the connection's to send, and 101 is
 * [H1Server.switchTo]'s.
 */
@ExperimentalHttpApi
public class NotAFinalStatus(
    public val status: Status,
) : IllegalArgumentException() {
    override fun toString(): String = "NotAFinalStatus($status)"
}
