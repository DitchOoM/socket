@file:MustUseReturnValues

package com.ditchoom.http.client

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Url
import com.ditchoom.http.api.HttpResult
import com.ditchoom.io.ExperimentalIoApi

// The verbs of a client and of one of its origins. Each is one line over the same call; what they do not cover is an [HttpRequest].

/** Sends [request]; a 2xx's content as [decoder] reads it; [track] is told what the call does. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpClient.send(
    request: HttpRequest,
    decoder: BodyDecoder<T>,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = caller.whole(request, decoder, track)

/** Opens a call that asks nothing beyond its method and place. */
@PublishedApi
internal suspend fun Caller.openPlain(
    method: Method,
    to: Origin,
    target: RequestTarget,
    track: CallTracking = CallTracking.Default,
): OpenedCall = open(method, to, target, Asked.Nothing, track)

/** GET [url]: a 2xx's content as [decoder] reads it, any other answer as its own case; [track] is told what the call does. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpClient.get(
    url: Url,
    decoder: BodyDecoder<T>,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = caller.whole(Method.Get, url.origin, url.target, Asked.Nothing, decoder, track)

/** DELETE [url]: a 2xx's content as [decoder] reads it, any other answer as its own case; [track] is told what the call does. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpClient.delete(
    url: Url,
    decoder: BodyDecoder<T>,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = caller.whole(Method.Delete, url.origin, url.target, Asked.Nothing, decoder, track)

/** POST [content] to [url]; [track] is told what the call does. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpClient.post(
    url: Url,
    content: HttpContent,
    decoder: BodyDecoder<T>,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = caller.whole(Method.Post, url.origin, url.target, Asked.content(content), decoder, track)

/** PUT [content] to [url]; [track] is told what the call does. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpClient.put(
    url: Url,
    content: HttpContent,
    decoder: BodyDecoder<T>,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = caller.whole(Method.Put, url.origin, url.target, Asked.content(content), decoder, track)

/** PATCH [content] to [url]; [track] is told what the call does. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpClient.patch(
    url: Url,
    content: HttpContent,
    decoder: BodyDecoder<T>,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = caller.whole(Method.Patch, url.origin, url.target, Asked.content(content), decoder, track)

/** GET [url], and runs [read] on a 2xx as it arrives (see [HttpClient.send]). */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend inline fun <T> HttpClient.get(
    url: Url,
    read: HttpResponse.() -> T,
): HttpResult<T> = caller.openPlain(Method.Get, url.origin, url.target).reading(read)

/** As [get] with a [read], and [track] is told what the call does. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend inline fun <T> HttpClient.get(
    url: Url,
    track: CallTracking,
    read: HttpResponse.() -> T,
): HttpResult<T> = caller.openPlain(Method.Get, url.origin, url.target, track).reading(read)

/** HEAD [url], which has no content: [read] sees the head of a 2xx, `head.toHead(BufferFactory.managed())` keeps it. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend inline fun <T> HttpClient.head(
    url: Url,
    read: HttpResponse.() -> T,
): HttpResult<T> = caller.openPlain(Method.Head, url.origin, url.target).reading(read)

/** As [head] with a [read], and [track] is told what the call does. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend inline fun <T> HttpClient.head(
    url: Url,
    track: CallTracking,
    read: HttpResponse.() -> T,
): HttpResult<T> = caller.openPlain(Method.Head, url.origin, url.target, track).reading(read)

/** GET the URL [url] is the text of; a text that is none is `NotSent(BadUrl)`; [track] is told what the call does. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpClient.get(
    url: String,
    decoder: BodyDecoder<T>,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = caller.whole(HttpRequest.of(Method.Get, url), decoder, track)

/** DELETE the URL [url] is the text of; a text that is none is `NotSent(BadUrl)`; [track] is told what the call does. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpClient.delete(
    url: String,
    decoder: BodyDecoder<T>,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = caller.whole(HttpRequest.of(Method.Delete, url), decoder, track)

/** POST [content] to the URL [url] is the text of; a text that is none is `NotSent(BadUrl)`; [track] is told what the call does. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpClient.post(
    url: String,
    content: HttpContent,
    decoder: BodyDecoder<T>,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = caller.whole(HttpRequest.of(Method.Post, url).withContent(content), decoder, track)

/** PUT [content] to the URL [url] is the text of; a text that is none is `NotSent(BadUrl)`; [track] is told what the call does. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpClient.put(
    url: String,
    content: HttpContent,
    decoder: BodyDecoder<T>,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = caller.whole(HttpRequest.of(Method.Put, url).withContent(content), decoder, track)

/** PATCH [content] to the URL [url] is the text of; a text that is none is `NotSent(BadUrl)`; [track] is told what the call does. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpClient.patch(
    url: String,
    content: HttpContent,
    decoder: BodyDecoder<T>,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = caller.whole(HttpRequest.of(Method.Patch, url).withContent(content), decoder, track)

/** GET the URL [url] is the text of (`NotSent(BadUrl)` for a text that is none), and runs [read] on a 2xx as it arrives (see [HttpClient.send]). */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend inline fun <T> HttpClient.get(
    url: String,
    read: HttpResponse.() -> T,
): HttpResult<T> = caller.open(HttpRequest.of(Method.Get, url), CallTracking.Default).reading(read)

/** As [get] with a [read], and [track] is told what the call does. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend inline fun <T> HttpClient.get(
    url: String,
    track: CallTracking,
    read: HttpResponse.() -> T,
): HttpResult<T> = caller.open(HttpRequest.of(Method.Get, url), track).reading(read)

/** HEAD the URL [url] is the text of (`NotSent(BadUrl)` for a text that is none), which has no content: [read] sees the head of a 2xx, `head.toHead(BufferFactory.managed())` keeps it. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend inline fun <T> HttpClient.head(
    url: String,
    read: HttpResponse.() -> T,
): HttpResult<T> = caller.open(HttpRequest.of(Method.Head, url), CallTracking.Default).reading(read)

/** As [head] with a [read], and [track] is told what the call does. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend inline fun <T> HttpClient.head(
    url: String,
    track: CallTracking,
    read: HttpResponse.() -> T,
): HttpResult<T> = caller.open(HttpRequest.of(Method.Head, url), track).reading(read)

/** The result of a call that a codec's module cannot send, because of [why]; [track] is told that it is over. */
@ExperimentalHttpApi
@InternalHttpApi
public fun HttpClient.notSent(
    why: RequestNotSent,
    track: CallTracking,
): HttpResult<Nothing> = caller.notSent(why, track)

/** As [HttpClient.notSent], of a call on this origin. */
@ExperimentalHttpApi
@InternalHttpApi
public fun HttpOrigin.notSent(
    why: RequestNotSent,
    track: CallTracking,
): HttpResult<Nothing> = caller.notSent(why, track)

/** One call on this origin, whatever its method: what a codec's module builds its verbs on. */
@ExperimentalHttpApi
@InternalHttpApi
public suspend fun <T : Any> HttpOrigin.send(
    method: Method,
    target: RequestTarget,
    content: HttpContent,
    decoder: BodyDecoder<T>,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = caller.whole(method, origin, target, Asked.content(content), decoder, track)

/** GET [target] on this origin; [track] is told what the call does, through the origin's interceptors too. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpOrigin.get(
    target: RequestTarget,
    decoder: BodyDecoder<T>,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = caller.whole(Method.Get, origin, target, Asked.Nothing, decoder, track)

/** DELETE [target] on this origin, told to [track]. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpOrigin.delete(
    target: RequestTarget,
    decoder: BodyDecoder<T>,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = caller.whole(Method.Delete, origin, target, Asked.Nothing, decoder, track)

/** POST [content] to [target] on this origin, told to [track]. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpOrigin.post(
    target: RequestTarget,
    content: HttpContent,
    decoder: BodyDecoder<T>,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = caller.whole(Method.Post, origin, target, Asked.content(content), decoder, track)

/** PUT [content] to [target] on this origin, told to [track]. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpOrigin.put(
    target: RequestTarget,
    content: HttpContent,
    decoder: BodyDecoder<T>,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = caller.whole(Method.Put, origin, target, Asked.content(content), decoder, track)

/** PATCH [content] to [target] on this origin, told to [track]. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpOrigin.patch(
    target: RequestTarget,
    content: HttpContent,
    decoder: BodyDecoder<T>,
    track: CallTracking = CallTracking.Default,
): HttpResult<T> = caller.whole(Method.Patch, origin, target, Asked.content(content), decoder, track)

/** GET [target] on this origin, and runs [read] on a 2xx as it arrives (see [HttpClient.send]), told to [track]. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend inline fun <T> HttpOrigin.get(
    target: RequestTarget,
    track: CallTracking = CallTracking.Default,
    read: HttpResponse.() -> T,
): HttpResult<T> = caller.openPlain(Method.Get, origin, target, track).reading(read)

/** HEAD [target] on this origin, which has no content: [read] sees the head of a 2xx, `head.toHead(BufferFactory.managed())` keeps it. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend inline fun <T> HttpOrigin.head(
    target: RequestTarget,
    track: CallTracking = CallTracking.Default,
    read: HttpResponse.() -> T,
): HttpResult<T> = caller.openPlain(Method.Head, origin, target, track).reading(read)
