package com.ditchoom.http.server

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Responded
import com.ditchoom.io.ExperimentalIoApi

/** A request handler for any HTTP version: what [HttpListener.serve] takes, written against the exchange every version shares. */
@ExperimentalHttpApi
@ExperimentalIoApi
public typealias ServerHandler = suspend ServerExchange.() -> Responded

/**
 * Wraps one [ServerHandler] to make another, so what every request needs (a clock, a check, a mapping of failures) is written once and
 * works for HTTP/1.1, HTTP/2 and HTTP/3 alike. A filter runs around the handler: it can act before and after it, catch what it throws, or
 * answer itself and not call `next`. It cannot edit a response the handler already wrote, because the response is streamed.
 *
 * ```kotlin given="listener: HttpListener<ServerExchange>, log: (String, Duration) -> Unit"
 * import com.ditchoom.http.Status
 * import com.ditchoom.http.count
 * import com.ditchoom.http.server.HttpListener
 * import com.ditchoom.http.server.ServerExchange
 * import com.ditchoom.http.server.ServerFilter
 * import com.ditchoom.http.server.ServerHandler
 * import com.ditchoom.http.server.then
 * import com.ditchoom.sansio.FieldName
 * import kotlin.time.Duration
 * import kotlin.time.TimeSource
 *
 * val timing: ServerFilter = { next ->
 *     {
 *         val start = TimeSource.Monotonic.markNow()
 *         try {
 *             next(this)
 *         } finally {
 *             log(request.head.target.toString(), start.elapsedNow())
 *         }
 *     }
 * }
 * val requireApiKey: ServerFilter = { next ->
 *     {
 *         if (request.head.fields.count(FieldName("x-api-key")) == 0) respond(Status.Unauthorized) else next(this)
 *     }
 * }
 * val answer: ServerHandler = { respond(Status.NoContent) }
 * listener.serve(handler = timing.then(requireApiKey).then(answer))
 * ```
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public typealias ServerFilter = (ServerHandler) -> ServerHandler

/** `a.then(b)` runs `a` outside `b`. */
@ExperimentalHttpApi
@ExperimentalIoApi
public infix fun ServerFilter.then(next: ServerFilter): ServerFilter = { handler -> this(next(handler)) }

/** This filter around [handler]: the handler to give to [HttpListener.serve]. */
@ExperimentalHttpApi
@ExperimentalIoApi
public fun ServerFilter.then(handler: ServerHandler): ServerHandler = this(handler)
