package com.ditchoom.http.h3

import com.ditchoom.http.h3.server.Http3ServerExchange
import com.ditchoom.http.h3.server.Responded
import com.ditchoom.http.h3.server.bindHttp3

/*
 * Composable server-side middleware for bindHttp3, in the http4k `Filter` style but fitted to
 * this library's imperative, zero-copy request handling.
 *
 * Http3RequestHandler is EXACTLY the type bindHttp3's onRequest already takes — a suspend lambda
 * with Http3ServerExchange as receiver — so a composed chain is handed straight to onRequest with no
 * adapter. A Http3RequestFilter wraps one handler to produce another, so cross-cutting concerns (auth,
 * logging, metrics, error mapping) are written once and stacked with `then`:
 *
 *   val timing: Http3RequestFilter = { next -> {
 *       val start = monotonicNow()         // this: Http3ServerExchange
 *       try { next(this) } finally { record(request.path.text, monotonicNow() - start) }
 *   } }
 *   val requireApiKey: Http3RequestFilter = { next -> {
 *       if ((0 until request.headers.size).none { request.headers.nameIs(it, FieldName("x-api-key")) }) response.send(Status.Unauthorized)  // short-circuit: skip next
 *       else next(this)
 *   } }
 *
 *   bindHttp3(Quiche, ..., at = BindTo.Ephemeral, onRequest = timing.then(requireApiKey).then { response.send(Status.Ok) }) { ... }
 *
 * A handler returns the Responded its response call gave, so a filter that does not call `next` answers itself and one that does returns what `next` returned.
 *
 * Because handlers write to Http3ServerExchange.response IMPERATIVELY (zero-copy — there is no
 * materialized response *value* to transform), a filter runs *around* the inner handler. It can act
 * before/after it, catch its exceptions, or short-circuit by sending a response and NOT calling `next`.
 * It deliberately CANNOT post-edit headers/body the inner handler already wrote to the wire — that's the
 * trade for streaming, and the reason this is a filter set rather than a value-oriented (Request)->Response
 * API.
 */

/** The request-handler shape [bindHttp3] already accepts for `onRequest`. */
typealias Http3RequestHandler = suspend Http3ServerExchange.() -> Responded

/** Wraps a [Http3RequestHandler] to produce another. Compose with [then]; apply by [then]-ing a handler. */
typealias Http3RequestFilter = (Http3RequestHandler) -> Http3RequestHandler

/** Compose two filters: `a.then(b)` runs `a`'s wrapping OUTSIDE `b`'s (outermost-first). */
infix fun Http3RequestFilter.then(next: Http3RequestFilter): Http3RequestFilter = { handler -> this(next(handler)) }

/** Apply this filter (chain) to the terminal [handler], yielding the value to hand to `onRequest`. */
fun Http3RequestFilter.then(handler: Http3RequestHandler): Http3RequestHandler = this(handler)
