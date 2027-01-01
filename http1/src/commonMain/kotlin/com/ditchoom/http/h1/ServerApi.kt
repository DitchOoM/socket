package com.ditchoom.http.h1

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpLimit
import com.ditchoom.http.RequestEvents
import com.ditchoom.http.Status
import com.ditchoom.sansio.LimitOutOfRange
import kotlin.jvm.JvmInline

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
 * What a server has for HTTP/1.1 alone. What every version has is [com.ditchoom.http.server.HttpServerOptions]. Built from [Default] with one `with…` per
 * field, each returning a new value.
 */
@ExperimentalHttpApi
public class H1ServerSettings private constructor(
    /**
     * The requests read and not yet answered whole, at most (pipelining, RFC 9112 §9.3.2). A request past it is not
     * read: the connection closes after answering the ones before it, which the client retries.
     */
    public val maxInFlight: Int,
) {
    /** @throws LimitOutOfRange when [requests] is less than one. */
    public fun withMaxInFlight(requests: Int): H1ServerSettings {
        if (requests < 1) throw LimitOutOfRange(HttpLimit.InFlightRequests, requests.toLong())
        return H1ServerSettings(requests)
    }

    override fun toString(): String = "H1ServerSettings(maxInFlight=$maxInFlight)"

    public companion object {
        /** 16 requests in flight. */
        public val Default: H1ServerSettings = H1ServerSettings(16)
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
