@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, ExperimentalIoApi::class, InternalHttpApi::class, InternalIoApi::class)
@file:MustUseReturnValues

package com.ditchoom.http.client

import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.http.BadUrl
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RedirectChain
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Trailers
import com.ditchoom.http.UrlParse
import com.ditchoom.http.UrlProblem
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.api.HttpResultOr
import com.ditchoom.http.responseLost
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Lent
import com.ditchoom.io.ReceiveStream
import com.ditchoom.io.ScopedReads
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
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * The HTTP client: one for every origin and every version, made once with [httpClient] and owned by the [ConnectionScope] that made it. An
 * app keeps one. HTTP says header and body where this client says field and content, the words of RFC 9110 (`withField`, `HttpContent`):
 * a header is a field of the head, and a body is the content of a message.
 *
 * ## Get something
 *
 * ```kotlin given="appScope: CoroutineScope"
 * val net = ConnectionScope(appScope) // one stored owner: when it ends, its connections end
 * val http = net.httpClient()
 * when (val greeting = http.get("https://api.example.com/greeting", Bodies.Text)) {
 *     is HttpResult.Success -> println(greeting.value)
 *     is HttpResult.ClientError.NotFound -> println("no greeting today")
 *     is Unsuccessful -> println("failed: $greeting")
 * }
 * ```
 *
 * The block after `get` (and after `send`, `head`) reads the answer; it never sets the request up. Ktor's block sets the request up, which is
 * [HttpRequest] here:
 *
 * ```kotlin given="http: HttpClient"
 * val size =
 *     http.get("https://files.example.com/videos/42") { // a big answer: read as it arrives, in the block
 *         var bytes = 0L
 *         body.readEach {
 *             bytes += remaining
 *             skip()
 *         }
 *         bytes
 *     }
 * println(size)
 * ```
 *
 * ## Send and read JSON
 *
 * The JSON part is the small module `http-json`. A type that is not `@Serializable` compiles, and the call is then `NotSent` with the reason.
 *
 * ```kotlin top
 * @Serializable
 * class NewNote(val text: String)
 *
 * @Serializable
 * class Note(val id: Long, val text: String)
 *
 * suspend fun addNote(http: HttpClient, text: String): HttpResult<Note> {
 *     val api = http.withCodec(JsonCodec(Json))
 *     return api.post("https://api.example.com/notes", NewNote(text))
 * }
 * ```
 *
 * ## Download a big file, with progress
 *
 * The bytes go to the file as they arrive. The answer is a result around a result: the call's (`HttpResult`), and the file's (`Outcome`),
 * so a full disk is not a `Success`.
 *
 * ```kotlin top
 * import com.ditchoom.file.*
 * import com.ditchoom.file.path.FilePath
 *
 * suspend fun download(http: HttpClient, url: String, file: FilePath, show: (Long) -> Unit): HttpResult<Outcome<ByteCount, Failure>> {
 *     val request = HttpRequest.of(Method.Get, url)
 *     val track = CallTracking.Default.onDownload { show(it.received.inWholeBytes) }
 *     return http.send(request, track) {
 *         FileSystem.System.replace(file, Durability.OnDisk) { copy(from = body, to = writer()) }
 *     }
 * }
 * ```
 *
 * ## Upload a file
 *
 * A streamed content is written beside the call. When the file cannot be read, say why with [RequestBody.fail]: the call is then
 * `NoResponse` with that failure, and not a [LengthMismatch] for the bytes that were not written.
 *
 * ```kotlin top
 * import com.ditchoom.file.*
 * import com.ditchoom.file.path.FilePath
 *
 * suspend fun upload(http: HttpClient, url: String, file: FilePath): HttpResult<Unit> {
 *     val disk = FileSystem.System
 *     val size = disk.metadata(file).orReturn { return HttpResult.notSent(RequestNotSent.Intercepted(it)) }.size
 *     val photo =
 *         HttpContent.streamed("image/jpeg", TransferTotal.Known(size)) {
 *             val out = this
 *             disk.read(file) { copy(reader(), out) }.orReturn { fail(it) }
 *         }
 *     return http.send(HttpRequest.of(Method.Put, url).withContent(photo), Bodies.Discard)
 * }
 * ```
 *
 * ## Say what went wrong
 *
 * Nothing is thrown because of the network, and the compiler knows every case. Name the exact cases that matter first; the last line takes
 * the rest. `kind` is one of eleven and says what to tell the user.
 *
 * ```kotlin top
 * fun message(answer: HttpResult<Note>): String =
 *     when (answer) {
 *         is HttpResult.Success -> answer.value.text
 *         is HttpResult.ClientError.NotFound -> "It is gone"
 *         is HttpResult.NotSent -> "Nothing was sent"
 *         is Unsuccessful ->
 *             when (answer.kind) {
 *                 is FailureKind.Offline -> "You are offline"
 *                 is FailureKind.TooSlow -> "This takes too long"
 *                 else -> "Something went wrong"
 *             }
 *     }
 * ```
 *
 * ## Cancel, and limit the time
 *
 * Cancelling the coroutine ends that call, not the client. A limit on a whole call is Kotlin's `withTimeout`; `null` says that the time is
 * over and not whether the server has the request.
 *
 * ```kotlin top
 * suspend fun order(http: HttpClient, order: HttpContent): HttpResult<Unit>? =
 *     withTimeoutOrNull(30.seconds) { http.post("https://api.example.com/orders", order, Bodies.Discard) }
 *
 * fun startAndStop(screen: CoroutineScope, http: HttpClient) {
 *     val call = screen.launch { println(http.get("https://api.example.com/greeting", Bodies.Text)) }
 *     call.cancel()
 * }
 * ```
 *
 * ## Settings of the whole client
 *
 * ```kotlin top
 * val settings =
 *     HttpSettings.Default
 *         .withUserAgent(UserAgent.Text("Shop/3.1"))
 *         .withConnect(ConnectLimit.After.of(5.seconds)) // how long a dial may take
 *         .withSilence(Silence.After.of(20.seconds)) // how long nothing may move
 *         .withPool(PoolLimits.Default.withMaxConnections(4))
 *
 * fun shopClient(net: ConnectionScope): HttpClient = net.httpClient(settings)
 * ```
 *
 * ## Watch a call
 *
 * `onState`, `onUpload` and `onDownload` run on a thread of the connection, not always on the main thread: an app switches threads itself before it
 * touches the screen. The short calls (`get`, `post`, ...) take the [CallTracking] as their last argument, as `send` does.
 *
 * ```kotlin top
 * fun label(state: CallState): String =
 *     when (state) {
 *         is CallState.Queued -> "Waiting"
 *         is CallState.InFlight -> "Loading"
 *         is CallState.Ended -> "Done"
 *     }
 *
 * suspend fun load(http: HttpClient, url: String, show: (String) -> Unit): HttpResult<String> {
 *     val track = CallTracking.Default.onState { _, state -> show(label(state)) }
 *     return http.get(url, Bodies.Text, track)
 * }
 * ```
 *
 * ## What a call is
 *
 * A call never throws for the network: it is an [HttpResult]. `NotSent` means that the server certainly did not act on it; `NoResponse`
 * that it may have; `retry` of both says whether asking again can help. The client itself sends a request again in the first case, on another connection, once; and also, once, a GET, HEAD or
 * OPTIONS without content whose connection had carried requests before and ended without one byte of a response: that is what a server that
 * closes an idle connection at that very moment looks like. The observer is told ([com.ditchoom.http.RequestResent]).
 *
 * No call has a time limit of its own: use `withTimeout`. A cancelled call ends the smallest thing it can: its stream (HTTP/2, HTTP/3) or
 * its connection (HTTP/1.1). Main-thread safe: nothing blocks, connections are pumped on [HttpSettings.dispatcher], and content is decoded
 * off a main thread. What a request sets besides its method and URL (other fields, streamed content, its own redirects or silence limit) is
 * an [HttpRequest]; the versions are a setting of the client ([HttpSettings.withVersions]). One server with its own login is an [HttpOrigin] ([at]).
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
    public fun at(origin: Origin): HttpOrigin = HttpOrigin(caller, origin)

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
     * every connection now. The answer is [ShutdownReport.Clean.Confirmed] (every request got its response), or names each request that got no answer: `NotSent` is safe to send again,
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
): HttpClient = httpClientOver(SocketDials(settings.connect.applyTo(config), settings.tls, reach, settings), settings)

/** As [httpClient], each connection on a transport [to] makes, given where and with what TLS: what a test kit's run of an app gives it. HTTP/1.1. */
@ExperimentalHttpApi
@InternalHttpApi
@InternalSocketApi
public fun ConnectionScope.httpClientThrough(
    settings: HttpSettings,
    to: (Dial, ClientTls) -> Transport,
): HttpClient = httpClientOver(GivenDials(settings.connect.applyTo(config), settings.tls, to), settings)

internal fun ConnectionScope.httpClientOver(
    dials: Dials,
    settings: HttpSettings,
    buffers: BufferFactory = dials.memory,
    pause: (Int) -> Unit = Pool.NoPause,
): HttpClient {
    val core = HttpCore(dials, buffers, settings, this, pause, Resending.As(settings.resend))
    core.owned.takenOnto(this)
    return HttpClient(core)
}

// ── one call ─────────────────────────────────────────────────────────────────────────────────────────────────────

/** The writer of a call's request content, when it has one that runs beside it. */
internal sealed interface Writing : BlockStage {
    object Not : Writing

    class By(
        val writer: Writer,
        private val told: CallMeter,
    ) : Writing {
        private var came: Came = Came.Nothing

        fun has(result: HttpResultOr<*, *>) {
            came = Came.Result(result)
        }

        /** The writer is gone: the call's end is told now, what it came to or what the writer threw, whichever its caller gets. */
        fun tell(how: Wrote) {
            val came = came
            if (how is Wrote.Threw) {
                told.threw(how.error)
            } else if (how is Wrote.Failed) {
                told.answered(HttpResult.noResponse(responseLost(how.why)))
            } else if (came is Came.Result) {
                told.answered(came.result)
            }
        }
    }

    /** What the call that is written came to, until its writer is gone. */
    sealed interface Came {
        object Nothing : Came

        class Result(
            val result: HttpResultOr<*, *>,
        ) : Came
    }

    /** The call has [result], which [told] hears at once, or as the writer [end]s. */
    fun answered(
        told: CallMeter,
        result: HttpResultOr<*, *>,
    ) = if (this is By) has(result) else told.answered(result)

    /** The call is over: the writer is gone when this returns, and what it threw is thrown here. */
    suspend fun end() {
        // Only what the writer threw is told (thrown by [gone]): this call has no result of its own to change.
        gone().let { }
    }

    /** As [end], and the call's result is [result], or `NoResponse` of what the writer's block failed with ([RequestBody.fail]). */
    suspend fun <T> ended(result: HttpResult<T>): HttpResult<T> {
        val how = gone()
        return if (how is Wrote.Failed) HttpResult.noResponse(responseLost(how.why)) else result
    }

    private suspend fun gone(): Wrote {
        if (this !is By) return Wrote.All
        writer.end()
        val how = writer.wrote
        tell(how)
        if (how is Wrote.Threw) throw how.error
        return how
    }
}

/** What opening a call to be read by a block came to: a 2xx to read ([LentResponse]), or the call's result. */
@PublishedApi
internal sealed interface OpenedCall {
    class Over(
        val result: HttpResult<Nothing>,
    ) : OpenedCall
}

/** How far the block of a [LentResponse] is: a call whose block returned goes on with what is left of its [Writing]. */
internal sealed interface BlockStage {
    object Runs : BlockStage
}

/** Whether the block looked at the head: the [LentHead] made for it when it did. */
internal sealed interface Shown {
    object NotYet : Shown
}

/**
 * The 2xx of a call as its block reads it, its content too: one for each lending, and all that a block can keep of the call. What it kept is
 * refused once the block returned.
 *
 * It is the content's reads as well. A read takes the content's turn [inside] the lending, so one that a coroutine began before the block
 * returned and goes on with after it either has its turn, or keeps the content from the next call, or is refused here: it never
 * comes to a turn of the next call ([Lendings]).
 */
@PublishedApi
internal class LentResponse(
    exchange: Exchange,
) : ScopedReads(),
    OpenedCall,
    HttpResponse,
    ReceiveStream {
    // One is made for each call: what the exchange or its content can say has no field here. The exchange may have another content by the time
    // a late read asks, so the content is named here, and the exchange through it.
    private val content = exchange.content
    private val number = exchange.lendings.now
    private var block: BlockStage = BlockStage.Runs

    private val exchange: Exchange get() = content.exchange

    /** Who writes the request's content still, once the block is over. */
    private val writing: Writing
        get() =
            when (val now = block) {
                is Writing -> now
                BlockStage.Runs -> Writing.Not
            }

    /** The block returned its value. A field here, not a local where the block is inlined: that would be an object of its own. */
    fun ran() {
        block = exchange.writing
    }

    fun hasRun(): Boolean = block !== BlockStage.Runs

    /** Throws once the block the response was lent to is over. */
    fun ensureLends() {
        if (!exchange.lendings.isOpen(number)) throw ResponseAfterBlock()
    }

    /** Runs [look] while the lending lasts: what it finds of the content is this call's until it is done. It never suspends. */
    private inline fun <R> inside(look: () -> R): R {
        if (!exchange.lendings.enter(number)) throw ResponseAfterBlock()
        try {
            return look()
        } finally {
            exchange.lendings.exit(number)
        }
    }

    /** What [look] finds of the exchange, which may be another call's by the time it is found: refused then, whatever it came to. */
    internal inline fun <R> ofCall(look: () -> R): R {
        val found =
            try {
                inside(look)
            } catch (e: Throwable) {
                ensureLends()
                throw e
            }
        ensureLends()
        return found
    }

    override val head: ReceivedHead
        get() {
            // Looked at before the lending is: a content is another call's only once this one's lending is over.
            val now = content.shown
            ensureLends()
            if (now is LentHead) return now
            return ofCall { exchange.lentHead(this).also { content.shown = it } }
        }
    override val body: ReceiveStream
        get() {
            ensureLends()
            return this
        }
    override val chain: RedirectChain get() = ofCall { exchange.chain() }

    /** How far the content lent has come. */
    override val download: TransferProgress get() =
        inside {
            val told = exchange.tracking
            if (told === CallMeter.Off) content.progress() else told.download
        }

    override fun trailers(): Trailers = inside { content.trailers() }

    override val readPolicy: Deadline get() = Deadline.UntilClosed
    override val scopedReads: ScopedReads
        get() {
            ensureLends()
            return this
        }

    // ── the reads: the content's, whose turn is taken inside the lending ───────────────────────────────────────────

    private val reads: ScopedReads get() = content.scopedReads
    override val keepsIn: BufferFactory get() = reads.keepsIn
    override val lent: Lent get() = reads.lent
    override val decoded get() = reads.decoded

    override fun takeNow(atLeast: Int): Any = inside { reads.takeNow(atLeast) }

    override suspend fun takeWaiting(
        policy: Deadline,
        atLeast: Int,
    ): Any = reads.takeWaiting(policy, atLeast)

    override fun landed(
        answer: Any,
        atLeast: Int,
    ): Any = reads.landed(answer, atLeast)

    override fun waitThrew(thrown: Throwable): Any = reads.waitThrew(thrown)

    override fun blockThrew() = reads.blockThrew()

    override fun readDone() = reads.readDone()

    override fun <D> frameNow(
        decoder: D,
        maxFrameBytes: ByteCount,
    ): Any where D : Decoder<*>, D : FrameDetector = inside { reads.frameNow(decoder, maxFrameBytes) }

    override suspend fun <D> frameWaiting(
        decoder: D,
        maxFrameBytes: ByteCount,
        policy: Deadline,
    ): Any where D : Decoder<*>, D : FrameDetector = reads.frameWaiting(decoder, maxFrameBytes, policy)

    override fun frameDone() = reads.frameDone()

    /** The block returned [value]: the call's success, unless a read of its content saw it cut. The call is given back; [finishWriting] follows. */
    fun <T> finished(value: T): HttpResult<T> {
        // Asked first: once it is over, the exchange may be another call's.
        val told = exchange.tracking
        val result = resultOf(value)
        exchange.lentOver()
        // The look stays here: nothing of a call nobody follows leaves this function but its result.
        if (told !== CallMeter.Off) writing.answered(told, result)
        return result
    }

    private fun <T> resultOf(value: T): HttpResult<T> {
        val seen = content.seen
        return if (seen is PieceInbox.Peer.Over &&
            seen.end != End.PeerFinished
        ) {
            exchange.incomplete(seen.end)
        } else {
            HttpResult.Success(value, exchange.lentStatus)
        }
    }

    /** The block threw [error], or was cancelled with it: told before [left], which follows. */
    fun threw(error: Throwable) {
        val told = exchange.tracking
        if (told !== CallMeter.Off) told.threw(error)
    }

    /** The block threw, was cancelled, or returned from the function around the call. As [finished]. */
    fun left() {
        block = exchange.writing
        val told = exchange.tracking
        // Unless it threw, which was told: a block that returns from the function around the call ends it as one that returns its value does.
        if (told !== CallMeter.Off) writing.answered(told, resultOf(Unit))
        exchange.lentOver()
    }

    /** Whether something writes the request's content beside the call: its own suspension, which most calls never need. */
    fun hasWriter(): Boolean = writing !== Writing.Not

    /** The writer is gone when this returns, and what it threw is thrown here. */
    suspend fun finishWriting() = writing.end()

    /** As [finishWriting], and the call's result: [result], or the failure of the writer's block ([RequestBody.fail]). */
    suspend fun <T> finishWriting(result: HttpResult<T>): HttpResult<T> = writing.ended(result)
}

/** The response of a call was used after the block it was lent to: keep what you need of it inside the block (`head.toHead`, `copy`, `retain`). */
@ExperimentalHttpApi
public class ResponseAfterBlock internal constructor() : IllegalStateException() {
    override fun toString(): String = "ResponseAfterBlock"
}

@PublishedApi
internal suspend inline fun <T> OpenedCall.reading(read: HttpResponse.() -> T): HttpResult<T> =
    when (this) {
        is OpenedCall.Over -> result
        is LentResponse -> {
            // A `return` in the block leaves the function around the call and skips everything but this finally.
            val value =
                try {
                    read(this).also { ran() }
                } catch (e: Throwable) {
                    threw(e)
                    throw e
                } finally {
                    if (!hasRun()) {
                        left()
                        if (hasWriter()) finishWriting()
                    }
                }
            val result = finished(value)
            if (hasWriter()) finishWriting(result) else result
        }
    }

/** The exchange of one call, filled with its request. */
private fun Caller.exchangeOf(
    method: Method,
    to: Origin,
    target: RequestTarget,
    asked: Asked,
    track: CallMeter,
): Exchange {
    val by = if (asked.steps.isEmpty()) this else asked.steps.fold(this) { caller, step -> caller.after(step) }
    val exchange = by.begin(Routes.of(method), to)
    exchange.building {
        exchange.path(target.text)
        exchange.asks(
            asked.versions.or(core.settings.versions),
            asked.redirects.or(core.settings.redirects),
            track,
            asked.silence.or(core.settings.silence),
        )
        exchange.asksOfRefusals(asked.resend, asked.refusals)
        for (i in asked.names.indices) exchange.header(asked.names[i], asked.values[i])
    }
    return exchange
}

/** Gives [exchange] the request content: encoded now, or written from here on by a coroutine beside the call. */
private suspend fun Caller.filled(
    exchange: Exchange,
    content: HttpContent,
    track: CallMeter,
): Writing =
    when (content) {
        HttpContent.None -> Writing.Not
        is HttpContent.Whole -> {
            exchange.building { content.fill(exchange) }
            Writing.Not
        }
        is HttpContent.Streamed -> {
            val flow = Outflow(core.pipes.factory, core.dials.clock, track, content.total)
            exchange.building { exchange.streams(flow, content.contentType) }
            Writing.By(Writer(flow, currentCoroutineContext(), content.write), track)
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
    val progress = if (content is HttpContent.Streamed) track.counted(core.dials.clock) else track.follow(core.dials.clock)
    val exchange = exchangeOf(method, to, target, asked, progress)
    // The common call has nothing beside it: one frame, one wait.
    if (content === HttpContent.None) return BuiltRequest(exchange).readResult(decoder)
    val writing = filled(exchange, content, progress)
    val result =
        try {
            BuiltRequest(exchange).readResult(decoder)
        } catch (e: Throwable) {
            writing.end()
            throw e
        }
    if (writing is Writing.By) writing.has(result)
    return writing.ended(result)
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
    // A content that is written says how far it is ([RequestBody.upload]), so its call counts even when nobody is told.
    val tracking = if (asked.content is HttpContent.Streamed) track.counted(core.dials.clock) else track.follow(core.dials.clock)
    val exchange = exchangeOf(method, to, target, asked, tracking)
    // The common call sends nothing: no frame for it.
    val writing = if (asked.content === HttpContent.None) Writing.Not else filled(exchange, asked.content, tracking)
    try {
        if (exchange.startLent()) suspendCancellableCoroutine { exchange.submit(it) }
        if (!exchange.settleLent(currentCoroutineContext())) exchange.finishLent()
    } catch (e: Throwable) {
        writing.end()
        throw e
    }
    val opened = exchange.lentOrOver(writing)
    if (opened is OpenedCall.Over) {
        if (writing is Writing.By) writing.has(opened.result)
        writing.end()
    }
    return opened
}

@PublishedApi
internal suspend fun Caller.open(
    request: HttpRequest,
    track: CallTracking,
): OpenedCall =
    when (val url = request.url) {
        is UrlParse.Parsed -> open(request.method, url.url.origin, url.url.target, request.asked, track)
        is UrlParse.Invalid -> OpenedCall.Over(notACall(url.problem, track))
    }

internal suspend fun <T : Any> Caller.whole(
    request: HttpRequest,
    decoder: BodyDecoder<T>,
    track: CallTracking,
): HttpResult<T> =
    when (val url = request.url) {
        is UrlParse.Parsed -> whole(request.method, url.url.origin, url.url.target, request.asked, decoder, track)
        is UrlParse.Invalid -> notACall(url.problem, track)
    }

/** The result of a request whose URL is none, which whoever follows the call is told too. */
private fun Caller.notACall(
    why: UrlProblem,
    track: CallTracking,
): HttpResult<Nothing> = notSent(BadUrl(why), track)

/** The result of a call that ends in [why] before it is one, which whoever follows it is told too. */
internal fun Caller.notSent(
    why: RequestNotSent,
    track: CallTracking,
): HttpResult<Nothing> {
    val result = HttpResult.notSent(why)
    val told = track.follow(core.dials.clock)
    told.over(End.WeFinished)
    told.answered(result)
    return result
}
