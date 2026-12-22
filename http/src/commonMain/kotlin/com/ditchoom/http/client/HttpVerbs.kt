package com.ditchoom.http.client

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Url
import com.ditchoom.http.api.HttpResult
import com.ditchoom.io.ExperimentalIoApi

// The verbs of a client and of one of its origins. Each is one line over the same call; what they do not cover is an [HttpRequest].

/** Sends [request]; a 2xx's content as [decoder] reads it. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpClient.send(
    request: HttpRequest,
    decoder: BodyDecoder<T>,
    track: CallTracking = CallTracking.Off,
): HttpResult<T> = caller.whole(request, decoder, track)

/** Opens a call that asks nothing beyond its method and place. */
@PublishedApi
internal suspend fun Caller.openPlain(
    method: Method,
    to: Origin,
    target: RequestTarget,
): OpenedCall = open(method, to, target, Asked.Nothing, CallTracking.Off)

/** GET [url]: a 2xx's content as [decoder] reads it, any other answer as its own case. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpClient.get(
    url: Url,
    decoder: BodyDecoder<T>,
): HttpResult<T> = caller.whole(Method.Get, url.origin, url.target, Asked.Nothing, decoder, CallTracking.Off)

/** DELETE [url]: a 2xx's content as [decoder] reads it, any other answer as its own case. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpClient.delete(
    url: Url,
    decoder: BodyDecoder<T>,
): HttpResult<T> = caller.whole(Method.Delete, url.origin, url.target, Asked.Nothing, decoder, CallTracking.Off)

/** POST [content] to [url]. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpClient.post(
    url: Url,
    content: HttpContent,
    decoder: BodyDecoder<T>,
): HttpResult<T> = caller.whole(Method.Post, url.origin, url.target, Asked.content(content), decoder, CallTracking.Off)

/** PUT [content] to [url]. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpClient.put(
    url: Url,
    content: HttpContent,
    decoder: BodyDecoder<T>,
): HttpResult<T> = caller.whole(Method.Put, url.origin, url.target, Asked.content(content), decoder, CallTracking.Off)

/** PATCH [content] to [url]. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpClient.patch(
    url: Url,
    content: HttpContent,
    decoder: BodyDecoder<T>,
): HttpResult<T> = caller.whole(Method.Patch, url.origin, url.target, Asked.content(content), decoder, CallTracking.Off)

/** GET [url], and runs [read] on a 2xx as it arrives (see [HttpClient.send]). */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend inline fun <T> HttpClient.get(
    url: Url,
    read: HttpResponse.() -> T,
): HttpResult<T> = caller.openPlain(Method.Get, url.origin, url.target).reading(read)

/** HEAD [url], which has no content: [read] sees the head of a 2xx, `head.toHead(buffers)` keeps it. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend inline fun <T> HttpClient.head(
    url: Url,
    read: HttpResponse.() -> T,
): HttpResult<T> = caller.openPlain(Method.Head, url.origin, url.target).reading(read)

/** GET the URL [url] is the text of; a text that is none is `NotSent(BadUrl)`. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpClient.get(
    url: String,
    decoder: BodyDecoder<T>,
): HttpResult<T> = caller.whole(HttpRequest.of(Method.Get, url), decoder, CallTracking.Off)

/** DELETE the URL [url] is the text of; a text that is none is `NotSent(BadUrl)`. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpClient.delete(
    url: String,
    decoder: BodyDecoder<T>,
): HttpResult<T> = caller.whole(HttpRequest.of(Method.Delete, url), decoder, CallTracking.Off)

/** POST [content] to the URL [url] is the text of; a text that is none is `NotSent(BadUrl)`. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpClient.post(
    url: String,
    content: HttpContent,
    decoder: BodyDecoder<T>,
): HttpResult<T> = caller.whole(HttpRequest.of(Method.Post, url).withContent(content), decoder, CallTracking.Off)

/** PUT [content] to the URL [url] is the text of; a text that is none is `NotSent(BadUrl)`. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpClient.put(
    url: String,
    content: HttpContent,
    decoder: BodyDecoder<T>,
): HttpResult<T> = caller.whole(HttpRequest.of(Method.Put, url).withContent(content), decoder, CallTracking.Off)

/** PATCH [content] to the URL [url] is the text of; a text that is none is `NotSent(BadUrl)`. */
@ExperimentalHttpApi
public suspend fun <T : Any> HttpClient.patch(
    url: String,
    content: HttpContent,
    decoder: BodyDecoder<T>,
): HttpResult<T> = caller.whole(HttpRequest.of(Method.Patch, url).withContent(content), decoder, CallTracking.Off)

/** GET the URL [url] is the text of (`NotSent(BadUrl)` for a text that is none), and runs [read] on a 2xx as it arrives (see [HttpClient.send]). */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend inline fun <T> HttpClient.get(
    url: String,
    read: HttpResponse.() -> T,
): HttpResult<T> = caller.open(HttpRequest.of(Method.Get, url), CallTracking.Off).reading(read)

/** HEAD the URL [url] is the text of (`NotSent(BadUrl)` for a text that is none), which has no content: [read] sees the head of a 2xx, `head.toHead(buffers)` keeps it. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend inline fun <T> HttpClient.head(
    url: String,
    read: HttpResponse.() -> T,
): HttpResult<T> = caller.open(HttpRequest.of(Method.Head, url), CallTracking.Off).reading(read)

/** GET [target] on this origin. */
@ExperimentalHttpApi
public suspend fun <T : Any> Http.get(
    target: RequestTarget,
    decoder: BodyDecoder<T>,
): HttpResult<T> = caller.whole(Method.Get, origin, target, Asked.Nothing, decoder, CallTracking.Off)

/** DELETE [target] on this origin. */
@ExperimentalHttpApi
public suspend fun <T : Any> Http.delete(
    target: RequestTarget,
    decoder: BodyDecoder<T>,
): HttpResult<T> = caller.whole(Method.Delete, origin, target, Asked.Nothing, decoder, CallTracking.Off)

/** POST [content] to [target] on this origin. */
@ExperimentalHttpApi
public suspend fun <T : Any> Http.post(
    target: RequestTarget,
    content: HttpContent,
    decoder: BodyDecoder<T>,
): HttpResult<T> = caller.whole(Method.Post, origin, target, Asked.content(content), decoder, CallTracking.Off)

/** PUT [content] to [target] on this origin. */
@ExperimentalHttpApi
public suspend fun <T : Any> Http.put(
    target: RequestTarget,
    content: HttpContent,
    decoder: BodyDecoder<T>,
): HttpResult<T> = caller.whole(Method.Put, origin, target, Asked.content(content), decoder, CallTracking.Off)

/** PATCH [content] to [target] on this origin. */
@ExperimentalHttpApi
public suspend fun <T : Any> Http.patch(
    target: RequestTarget,
    content: HttpContent,
    decoder: BodyDecoder<T>,
): HttpResult<T> = caller.whole(Method.Patch, origin, target, Asked.content(content), decoder, CallTracking.Off)

/** GET [target] on this origin, and runs [read] on a 2xx as it arrives (see [HttpClient.send]). */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend inline fun <T> Http.get(
    target: RequestTarget,
    read: HttpResponse.() -> T,
): HttpResult<T> = caller.openPlain(Method.Get, origin, target).reading(read)

/** HEAD [target] on this origin, which has no content: [read] sees the head of a 2xx, `head.toHead(buffers)` keeps it. */
@ExperimentalHttpApi
@ExperimentalIoApi
public suspend inline fun <T> Http.head(
    target: RequestTarget,
    read: HttpResponse.() -> T,
): HttpResult<T> = caller.openPlain(Method.Head, origin, target).reading(read)
