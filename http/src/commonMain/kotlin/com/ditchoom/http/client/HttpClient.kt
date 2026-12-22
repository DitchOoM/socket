@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, ExperimentalIoApi::class, InternalHttpApi::class, InternalIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.http.BadUrl
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RedirectChain
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Trailers
import com.ditchoom.http.UrlParse
import com.ditchoom.http.api.HttpResult
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ReceiveStream
import com.ditchoom.io.pipe.PieceInbox
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.TransferProgress
import com.ditchoom.sansio.Transport
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.Reach
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import kotlinx.coroutines.currentCoroutineContext

/**
 * The HTTP client: one for every origin and every version, made with [httpClient] and owned by the [ConnectionScope] that made it.
 *
 * ```
 * val net = ConnectionScope(appScope)                       // one stored owner
 * val http = net.httpClient()
 * when (val user = http.get("https://api.example.com/users/1", JsonBody.decoder(Json, User.serializer()))) {
 *     is HttpResult.Success -> show(user.value)
 *     is HttpResult.ClientError.NotFound -> showMissing()
 *     is Unsuccessful -> showError(user)
 * }
 * val size = http.get("https://files.example.com/videos/42") { body.copyTo(file) }   // a big answer: read as it arrives
 * ```
 *
 * A call never throws for the network: it is an [HttpResult]. `NotSent` means that the server certainly did not act on it; `NoResponse`
 * that it may have. The client itself sends a request again in the first case, on another connection, once; and also, once, a GET, HEAD or
 * OPTIONS without content whose connection had carried requests before and ended without one byte of a response: that is what a server that
 * closes an idle connection at that very moment looks like. The observer is told ([com.ditchoom.http.RequestResent]).
 *
 * No call has a time limit of its own: use `withTimeout`. A cancelled call ends the smallest thing it can: its stream (HTTP/2, HTTP/3) or
 * its connection (HTTP/1.1). Main-thread safe: nothing blocks, connections are pumped on [HttpSettings.dispatcher], and content is decoded
 * off a main thread.
 */
@ExperimentalHttpApi
public class HttpClient internal constructor(
    internal val core: HttpCore,
) {
    @PublishedApi
    internal val caller: Caller = Caller(core, emptyList(), emptyArray())

    /** Where every buffer of this client comes from. */
    public val buffers: BufferFactory get() = core.buffers

    /** The clock this client's waits are measured on: what an interceptor (`retry`) should wait on. */
    public val clock: Clock get() = core.dials.clock

    /** This client's calls to [origin] alone, to give them interceptors, steps and credentials, and what a generated API runs on. */
    public fun at(origin: Origin): Http = Http(caller, origin)

    /** This client with the codec chosen once: a codec's module adds the verbs that need none at the call ([CodecHttp]). */
    public fun <C : HttpCodec> withCodec(codec: C): CodecHttp<C> = CodecHttp(this, codec)

    /**
     * Sends [request] and, for a 2xx, runs [read] on the response as it arrives; what [read] returns is the success's value. Every other
     * answer is its own case and [read] does not run. A 2xx whose content was cut, as a read of it saw, is [HttpResult.Incomplete] whatever
     * [read] returned. What [read] throws ends the call and goes on to the caller.
     */
    public suspend inline fun <T> send(
        request: HttpRequest,
        track: CallTracking = CallTracking.Default,
        read: HttpResponse.() -> T,
    ): HttpResult<T> = caller.open(request, track).reading(read)

    /**
     * Ends the client: [Shutdown.Graceful] refuses new calls and lets those under way finish, within its limit; [Shutdown.Immediate] cuts
     * every connection now. The answer is [ShutdownReport.Clean], or names each request that got no answer: `NotSent` is safe to send again,
     * `SentNoAck` may have been acted on. The owner's own end does the same. Safe to call twice.
     */
    public suspend fun shutdown(how: Shutdown = Shutdown.Graceful()): ShutdownReport = core.owned.closeAlone(how)

    override fun toString(): String = "HttpClient(${core.settings})"
}

/** The HTTP client of this owner: its connections end with the owner, or with [HttpClient.shutdown]. An app makes one and keeps it. */
@ExperimentalHttpApi
public fun ConnectionScope.httpClient(settings: HttpSettings = HttpSettings.Default): HttpClient = httpClientOn(settings, Reach.Os)

/** As [httpClient], its sockets from [reach]: what a test kit's network gives its own verb. */
@ExperimentalHttpApi
@InternalHttpApi
@InternalSocketApi
public fun ConnectionScope.httpClientOn(
    settings: HttpSettings,
    reach: Reach,
): HttpClient = httpClientOver(SocketDials(config, settings.tls, reach), settings)

/** As [httpClient], each connection on a transport [to] makes, given where and with what TLS: what a test kit's run of an app gives it. HTTP/1.1. */
@ExperimentalHttpApi
@InternalHttpApi
@InternalSocketApi
public fun ConnectionScope.httpClientThrough(
    settings: HttpSettings,
    to: (Dial, ClientTls) -> Transport,
): HttpClient = httpClientOver(GivenDials(config, settings.tls, to), settings)

internal fun ConnectionScope.httpClientOver(
    dials: Dials,
    settings: HttpSettings,
    buffers: BufferFactory = dials.memory,
): HttpClient {
    val core = HttpCore(dials, buffers, settings, this, Pool.NoPause, Resending.As(settings.resend))
    core.owned.takenOnto(this)
    return HttpClient(core)
}

// ── one call ─────────────────────────────────────────────────────────────────────────────────────────────────────

/** The writer of a call's request content, when it has one that runs beside it. */
internal sealed interface Writing {
    object Not : Writing

    class By(
        val writer: Writer,
    ) : Writing

    /** The call is over: the writer is gone when this returns, and what it threw is thrown here. */
    suspend fun end() {
        if (this !is By) return
        writer.end()
        val how = writer.wrote
        if (how is Wrote.Threw) throw how.error
    }
}

/** What opening a call to be read by a block came to: a 2xx to read, or the call's result. */
@PublishedApi
internal sealed interface OpenedCall {
    class Over(
        val result: HttpResult<Nothing>,
    ) : OpenedCall

    class Reading(
        val response: LentResponse,
    ) : OpenedCall
}

/** The 2xx of a call as its block reads it, and what has to be given back after. */
@PublishedApi
internal class LentResponse(
    private val exchange: Exchange,
    private val content: LentContent,
    private val writing: Writing,
    private val tracking: CallProgress,
) : HttpResponse {
    private val lent = exchange.lentHead()

    override val head: ReceivedHead get() = lent
    override val body: ReceiveStream get() = content
    override val chain: RedirectChain get() = exchange.chain()
    override val download: TransferProgress get() = tracking.download

    override fun trailers(): Trailers = content.trailers()

    /** The block returned [value]: the call's success, unless a read of its content saw it cut. */
    suspend fun <T> finished(value: T): HttpResult<T> {
        val seen = content.seen
        val result =
            if (seen is PieceInbox.Peer.Over &&
                seen.end != End.PeerFinished
            ) {
                exchange.incomplete()
            } else {
                HttpResult.Success(value, lent.status)
            }
        exchange.lentOver(content)
        writing.end()
        return result
    }

    /** The block threw, was cancelled, or returned from the function around the call. */
    suspend fun left() {
        exchange.lentOver(content)
        writing.end()
    }
}

@PublishedApi
internal suspend inline fun <T> OpenedCall.reading(read: HttpResponse.() -> T): HttpResult<T> =
    when (this) {
        is OpenedCall.Over -> result
        is OpenedCall.Reading -> {
            // A `return` in the block leaves the function around the call and skips everything but this finally.
            var ran = false
            val value =
                try {
                    response.read().also { ran = true }
                } finally {
                    if (!ran) response.left()
                }
            response.finished(value)
        }
    }

/** The exchange of one call, filled with its request. */
private fun Caller.exchangeOf(
    method: Method,
    to: Origin,
    target: RequestTarget,
    asked: Asked,
    track: CallProgress,
): Exchange {
    val exchange = begin(Routes.of(method), to)
    exchange.path(target.text)
    exchange.asks(asked.versions.or(core.settings.versions), asked.redirects.or(core.settings.redirects), track)
    for (i in asked.names.indices) exchange.header(asked.names[i], asked.values[i])
    return exchange
}

/** Gives [exchange] the request content: encoded now, or written from here on by a coroutine beside the call. */
private suspend fun Caller.filled(
    exchange: Exchange,
    content: HttpContent,
    track: CallProgress,
): Writing =
    when (content) {
        HttpContent.None -> Writing.Not
        is HttpContent.Whole -> {
            content.fill(exchange)
            Writing.Not
        }
        is HttpContent.Streamed -> {
            val flow = Outflow(core.buffers, core.dials.clock, track, content.total)
            exchange.streams(flow, content.contentType)
            Writing.By(Writer(flow, currentCoroutineContext(), content.write))
        }
    }

/** One call whose 2xx [decoder] reads whole. */
internal suspend fun <T : Any> Caller.whole(
    method: Method,
    to: Origin,
    target: RequestTarget,
    asked: Asked,
    decoder: BodyDecoder<T>,
    track: CallTracking,
): HttpResult<T> {
    val content = asked.content
    // A content that is written says how far it is ([RequestBody.upload]), so its call counts even when nobody is told.
    val progress = if (content is HttpContent.Streamed) track.counted() else track.follow()
    val exchange = exchangeOf(method, to, target, asked, progress)
    // The common call has nothing beside it: one frame, one wait.
    if (content === HttpContent.None) return exchange.readResult(decoder, core.settings.evidence.perFailureBytes)
    val writing = filled(exchange, content, progress)
    val result =
        try {
            exchange.readResult(decoder, core.settings.evidence.perFailureBytes)
        } catch (e: Throwable) {
            writing.end()
            throw e
        }
    writing.end()
    return result
}

/** One call whose 2xx a block reads. */
@PublishedApi
internal suspend fun Caller.open(
    method: Method,
    to: Origin,
    target: RequestTarget,
    asked: Asked,
    track: CallTracking,
): OpenedCall {
    // The response says how far it is, so the call counts even when nobody is told.
    val tracking = track.counted()
    val exchange = exchangeOf(method, to, target, asked, tracking)
    val writing = filled(exchange, asked.content, tracking)
    val lent =
        try {
            exchange.lend()
        } catch (e: Throwable) {
            writing.end()
            throw e
        }
    return when (lent) {
        is Lent.Open -> OpenedCall.Reading(LentResponse(exchange, lent.content, writing, tracking))
        is Lent.Answered -> {
            writing.end()
            OpenedCall.Over(lent.result)
        }
    }
}

@PublishedApi
internal suspend fun Caller.open(
    request: HttpRequest,
    track: CallTracking,
): OpenedCall =
    when (val url = request.url) {
        is UrlParse.Parsed -> open(request.method, url.url.origin, url.url.target, request.asked, track)
        is UrlParse.Invalid -> OpenedCall.Over(HttpResult.NotSent(BadUrl(url.problem)))
    }

internal suspend fun <T : Any> Caller.whole(
    request: HttpRequest,
    decoder: BodyDecoder<T>,
    track: CallTracking,
): HttpResult<T> =
    when (val url = request.url) {
        is UrlParse.Parsed -> whole(request.method, url.url.origin, url.url.target, request.asked, decoder, track)
        is UrlParse.Invalid -> HttpResult.NotSent(BadUrl(url.problem))
    }
