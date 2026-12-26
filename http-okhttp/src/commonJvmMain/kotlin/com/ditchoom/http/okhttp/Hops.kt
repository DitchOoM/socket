package com.ditchoom.http.okhttp

import com.ditchoom.http.HttpVersion
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Versions
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpContent
import com.ditchoom.http.client.HttpRequest
import com.ditchoom.http.client.Resend
import com.ditchoom.http.client.Silence
import com.ditchoom.http.valueText
import kotlinx.coroutines.CoroutineScope
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.EventListener
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.AsyncTimeout
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import java.io.IOException
import java.net.ProtocolException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds

/** OkHttp follows at most this many redirects and authentications in a row. */
private const val MAX_FOLLOW_UPS = 20

private const val UNKNOWN_LENGTH = -1L

/** Which versions a request may use: the HTTP client's own settings, or what the OkHttp client's `protocols` say. */
internal sealed interface VersionChoice {
    object Settings : VersionChoice

    class Only(
        val versions: Versions,
    ) : VersionChoice
}

/** The flight that a cancel must reach, if one is in the air. */
private sealed interface Live {
    object None : Live

    class In(
        val flight: Flight,
    ) : Live
}

/** What an answer asks for next. */
private sealed interface FollowUp {
    object Done : FollowUp

    class Send(
        val request: Request,
    ) : FollowUp
}

/**
 * The calls one OkHttp call is made of: the request, and as many follow-ups as the app's client asks for (redirects, the authenticator's
 * new request), each sent through the HTTP client, which is told not to follow redirects so that cookies, `Authorization` and the
 * app's own request bodies are treated as OkHttp treats them. What OkHttp's RetryAndFollowUp, Bridge and Cache interceptors do for a
 * network call is done here: the ones an app can see.
 */
internal class Hops(
    private val http: HttpClient,
    private val scope: CoroutineScope,
    private val versions: VersionChoice,
    private val protocols: List<Protocol>,
    private val routes: RouteCheck,
    private val chain: Interceptor.Chain,
) {
    private val call: Call = chain.call()
    private val events: EventListener = chain.eventListener
    private val live = AtomicReference<Live>(Live.None)
    private val timedOut = AtomicBoolean(false)

    private val stopped: () -> IOException = {
        if (timedOut.get()) timedOut() else IOException("Canceled")
    }

    fun run(): Response {
        call.addEventListener(
            object : EventListener() {
                override fun canceled(call: Call) {
                    when (val now = live.get()) {
                        Live.None -> Unit
                        is Live.In -> now.flight.cancel()
                    }
                }
            },
        )
        val nanos = call.timeout().timeoutNanos()
        // OkHttp's own timer stops when this function returns; the content of the answer is read after it, so a timer of the same kind
        // (okio's, which has a watchdog thread of its own) goes on until the call is over.
        val watch =
            object : AsyncTimeout() {
                override fun timedOut() {
                    timedOut.set(true)
                    call.cancel()
                }
            }
        if (nanos > 0L) {
            watch.timeout(nanos, TimeUnit.NANOSECONDS)
            watch.enter()
        }
        try {
            val response = followUps()
            when (val now = live.get()) {
                Live.None -> watch.exit().let { }
                is Live.In -> now.flight.afterEnd { watch.exit().let { } }
            }
            return response
        } catch (e: Throwable) {
            watch.exit().let { }
            throw e
        }
    }

    private fun followUps(): Response {
        var request = chain.request()
        val priors = ArrayList<Response>()
        while (true) {
            if (call.isCanceled()) throw stopped()
            val answered = hop(request)
            val response = if (priors.isEmpty()) answered else answered.newBuilder().priorResponse(priors.last()).build()
            val next =
                try {
                    followUp(response)
                } catch (e: Throwable) {
                    response.close()
                    throw e
                }
            when (next) {
                FollowUp.Done -> return response
                is FollowUp.Send -> {
                    if (priors.size >= MAX_FOLLOW_UPS) {
                        response.close()
                        throw ProtocolException("Too many follow-up requests: ${priors.size + 1}")
                    }
                    priors += response.withoutBody()
                    response.close()
                    request = next.request
                }
            }
        }
    }

    // ── one request ──────────────────────────────────────────────────────────────────────────────────────────────

    private fun hop(request: Request): Response {
        routes.verify(request.url, chain)
        val withCookies = withCookies(request)
        val bodyFailure = BodyFailure()
        val flight = Flight(scope, http, ours(withCookies, bodyFailure), request.url, stopped, bodyFailure)
        live.set(Live.In(flight))
        // A cancel that came before the flight was findable (the listener found none) is met here.
        if (call.isCanceled()) flight.cancel()
        events.requestHeadersStart(call)
        events.requestHeadersEnd(call, withCookies)
        flight.start()
        events.responseHeadersStart(call)
        val arrival = flight.awaitArrival()
        // The response names the request the app made, as OkHttp's follow-ups are made from it: without the cookies this hop added.
        val response = response(request, flight, arrival)
        events.responseHeadersEnd(call, response)
        saveCookies(response)
        return response
    }

    private fun response(
        request: Request,
        flight: Flight,
        arrival: Arrival,
    ): Response {
        val head = arrival.head
        val headers = headersOf(head.fields)
        val body: ResponseBody =
            when (arrival) {
                is Arrival.Streaming -> StreamingBody(call, events, flight, headers, lengthOf(request, head, headers))
                is Arrival.Whole -> WholeBody(headers, arrival.content, arrival.kept)
            }
        return Response
            .Builder()
            .request(request)
            .protocol(protocolOf(head, request))
            .code(head.status.code)
            .message(if (head.version == HttpVersion.Http2 || head.version == HttpVersion.Http3) "" else head.status.reasonPhrase)
            .headers(headers)
            .body(body)
            .trailers(
                object : okhttp3.TrailersSource {
                    override fun get(): okhttp3.Headers = flight.awaitTrailers()
                },
            ).build()
    }

    /** What the head says of the content's length; 0 where HTTP says that there is none, whatever the head says. */
    private fun lengthOf(
        request: Request,
        head: ResponseHead,
        headers: okhttp3.Headers,
    ): Long = if (request.method == "HEAD" || head.status.forbidsContent) 0L else headers.declaredLength()

    private fun protocolOf(
        head: ResponseHead,
        request: Request,
    ): Protocol =
        when (head.version) {
            HttpVersion.Http10 -> Protocol.HTTP_1_0
            HttpVersion.Http2 ->
                if (Protocol.H2_PRIOR_KNOWLEDGE in protocols &&
                    !request.isHttps
                ) {
                    Protocol.H2_PRIOR_KNOWLEDGE
                } else {
                    Protocol.HTTP_2
                }
            HttpVersion.Http3 -> Protocol.HTTP_3
            else -> Protocol.HTTP_1_1
        }

    // ── the request, as the HTTP client takes it ─────────────────────────────────────────────────────────────────

    private fun ours(
        request: Request,
        bodyFailure: BodyFailure,
    ): HttpRequest {
        var out = asked(request).withWholeRefusals()
        val body = request.body
        if (body != null) {
            val type = body.contentType()?.toString() ?: request.header("Content-Type") ?: UNTYPED
            out = out.withContent(content(body, type, bodyFailure))
        }
        when (versions) {
            VersionChoice.Settings -> Unit
            is VersionChoice.Only -> out = out.withVersions(versions.versions)
        }
        if (!chain.retryOnConnectionFailure) out = out.withResend(Resend.Never)
        return out.withSilence(silenceFor(body != null))
    }

    private fun content(
        body: okhttp3.RequestBody,
        type: String,
        bodyFailure: BodyFailure,
    ): HttpContent.Streamed {
        val sentBytes = AtomicLong()
        return streamedFrom(body, type, bodyFailure, { events.requestBodyStart(call) }) { count ->
            sentBytes.set(count)
            events.requestBodyEnd(call, count)
        }
    }

    /** OkHttp's read and write timeouts are one limit here: time without progress. Either one off is off, as a response may be waited for. */
    private fun silenceFor(hasBody: Boolean): Silence {
        val read = chain.readTimeoutMillis()
        val write = chain.writeTimeoutMillis()
        val limit = if (hasBody) maxOf(read, write).takeIf { read > 0 && write > 0 } else read.takeIf { it > 0 }
        return if (limit == null) Silence.Off else Silence.After.of(limit.toLong().milliseconds)
    }

    // ── what OkHttp's Bridge does with cookies ───────────────────────────────────────────────────────────────────

    private fun withCookies(request: Request): Request {
        val jar = chain.cookieJar
        if (jar === CookieJar.NO_COOKIES) return request
        val cookies = jar.loadForRequest(request.url)
        if (cookies.isEmpty()) return request
        return request.newBuilder().header("Cookie", cookies.joinToString("; ") { "${it.name}=${it.value}" }).build()
    }

    private fun saveCookies(response: Response) {
        val jar = chain.cookieJar
        if (jar === CookieJar.NO_COOKIES) return
        val cookies = Cookie.parseAll(response.request.url, response.headers)
        if (cookies.isNotEmpty()) jar.saveFromResponse(response.request.url, cookies)
    }

    // ── what OkHttp's RetryAndFollowUp does with an answer ───────────────────────────────────────────────────────

    private fun followUp(response: Response): FollowUp =
        when (response.code) {
            401 -> authenticated(response)
            407 -> throw ProtocolException("Received HTTP_PROXY_AUTH (407) code while not using proxy")
            300, 301, 302, 303, 307, 308 -> redirected(response)
            else -> FollowUp.Done
        }

    private fun authenticated(response: Response): FollowUp {
        val authenticator = chain.authenticator
        if (authenticator === Authenticator.NONE) return FollowUp.Done
        val next = authenticator.authenticate(null, response)
        return if (next == null || next.body?.isOneShot() == true) FollowUp.Done else FollowUp.Send(next)
    }

    private fun redirected(response: Response): FollowUp {
        if (!chain.followRedirects) return FollowUp.Done
        val request = response.request
        val location = response.header("Location") ?: return FollowUp.Done
        val url = request.url.resolve(location) ?: return FollowUp.Done
        if (url.scheme != request.url.scheme && !chain.followSslRedirects) return FollowUp.Done
        val builder = request.newBuilder()
        val method = request.method
        if (method != "GET" && method != "HEAD") {
            val keep = method == "PROPFIND" || response.code == 307 || response.code == 308
            if (method != "PROPFIND" && !keep) {
                builder.method("GET", null)
            } else {
                val body = if (keep) request.body else null
                if (body != null && body.isOneShot()) return FollowUp.Done
                builder.method(method, body)
            }
            if (!keep) {
                builder.removeHeader("Transfer-Encoding")
                builder.removeHeader("Content-Length")
                builder.removeHeader("Content-Type")
            }
        }
        if (url.host != request.url.host ||
            url.port != request.url.port ||
            url.scheme != request.url.scheme
        ) {
            builder.removeHeader("Authorization")
        }
        return FollowUp.Send(builder.url(url).build())
    }

    private fun Response.withoutBody(): Response =
        newBuilder()
            .body(
                object : ResponseBody() {
                    override fun contentType() = body.contentType()

                    override fun contentLength() = body.contentLength()

                    override fun source(): BufferedSource = throw PriorBodyUnreadable()
                },
            ).build()
}

/** `application/octet-stream`: what a recipient assumes of content that says no type (RFC 9110 section 8.3), for a request body that has none. */
private const val UNTYPED = "application/octet-stream"

/** The content of a 2xx, read as it arrives: each read takes the next piece the client lent, and the client waits for the next read. */
private class StreamingBody(
    private val call: Call,
    private val events: EventListener,
    private val flight: Flight,
    private val headers: okhttp3.Headers,
    private val length: Long,
) : ResponseBody() {
    private val source: BufferedSource =
        object : Source {
            private var current = Buffer()
            private var total = 0L
            private var started = false
            private var over = false

            override fun read(
                sink: Buffer,
                byteCount: Long,
            ): Long {
                if (!started) {
                    started = true
                    events.responseBodyStart(call)
                }
                if (over) return -1
                if (byteCount == 0L) return 0
                while (current.exhausted()) {
                    val next =
                        try {
                            flight.receive()
                        } catch (e: IOException) {
                            over = true
                            events.responseFailed(call, e)
                            throw e
                        }
                    when (next) {
                        Next.Done -> {
                            over = true
                            events.responseBodyEnd(call, total)
                            return -1
                        }
                        is Next.Piece -> current = next.buffer
                    }
                }
                val read = current.read(sink, byteCount)
                total += read
                return read
            }

            override fun timeout(): Timeout = Timeout.NONE

            override fun close() {
                if (!over) {
                    over = true
                    flight.cancel()
                }
            }
        }.buffer()

    override fun contentType() = headers["Content-Type"]?.let { it.toMediaTypeOrNull() }

    override fun contentLength(): Long = length

    override fun source(): BufferedSource = source
}

private fun okhttp3.Headers.declaredLength(): Long = this["Content-Length"].orEmpty().toLongOrNull() ?: UNKNOWN_LENGTH

/** The content of any other answer: all that the client kept of it; if there was more, or should have been, reading past it fails rather than ends. */
private class WholeBody(
    private val headers: okhttp3.Headers,
    private val content: Buffer,
    private val kept: Kept,
) : ResponseBody() {
    private val length: Long = if (kept == Kept.All) content.size else headers.declaredLength()
    private val source: BufferedSource =
        object : Source {
            override fun read(
                sink: Buffer,
                byteCount: Long,
            ): Long {
                val read = content.read(sink, byteCount)
                if (read != -1L) return read
                when (kept) {
                    Kept.All -> return read
                    Kept.CutByServer -> throw ProtocolException("unexpected end of stream")
                    Kept.CutByClient ->
                        throw ProtocolException(
                            "the server sent more than the HTTP client keeps of an answer that is no 2xx (HttpSettings.maxContentBytes)",
                        )
                }
            }

            override fun timeout(): Timeout = Timeout.NONE

            override fun close() = content.clear()
        }.buffer()

    override fun contentType() = headers["Content-Type"]?.let { it.toMediaTypeOrNull() }

    override fun contentLength(): Long = length

    override fun source(): BufferedSource = source
}

internal fun headersOf(fields: com.ditchoom.sansio.Fields): okhttp3.Headers {
    val out = okhttp3.Headers.Builder()
    for (i in 0 until fields.size) out.addUnsafeNonAscii(fields.name(i).text, utf8Of(fields.valueText(i)))
    return out.build()
}

/** [octets], one char for each, read as the UTF-8 that OkHttp takes a field's value for. */
private fun utf8Of(octets: String): String =
    if (octets.all { it < '\u0080' }) octets else Buffer().writeString(octets, Charsets.ISO_8859_1).readUtf8()

/** What OkHttp's `stripBody` is: the body of an answer that was followed is not there to read. */
internal class PriorBodyUnreadable : IllegalStateException("Cannot read raw response body of a redirect or an authentication.")
