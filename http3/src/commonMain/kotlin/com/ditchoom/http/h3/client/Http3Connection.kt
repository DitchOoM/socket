@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class, InternalSocketApi::class, com.ditchoom.quic.InternalQuicApi::class)

package com.ditchoom.http.h3.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Authority
import com.ditchoom.http.FieldList
import com.ditchoom.http.Method
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Scheme
import com.ditchoom.http.Status
import com.ditchoom.http.PseudoRules
import com.ditchoom.http.h3.BodyBound
import com.ditchoom.http.h3.ConnectionAborted
import com.ditchoom.http.h3.CriticalStreamGuard
import com.ditchoom.http.h3.CriticalStreamType
import com.ditchoom.http.h3.DEFAULT_MAX_FIELD_SECTION_SIZE
import com.ditchoom.http.h3.DecoderStreamWrite
import com.ditchoom.http.h3.GoAwayId
import com.ditchoom.http.h3.GoAwayReceived
import com.ditchoom.http.h3.H3Role
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.Http3DataPiece
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3Fault
import com.ditchoom.http.h3.Http3Frame
import com.ditchoom.http.h3.Http3FrameContext
import com.ditchoom.http.h3.Http3FrameType
import com.ditchoom.http.h3.Http3Layer
import com.ditchoom.http.h3.Http3MessageRules
import com.ditchoom.http.h3.Http3Setting
import com.ditchoom.http.h3.Http3SettingId
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.Http3StreamId
import com.ditchoom.http.h3.Http3StreamReader
import com.ditchoom.http.h3.Http3StreamType
import com.ditchoom.http.h3.Http3StreamWriter
import com.ditchoom.http.h3.Http3TransportException
import com.ditchoom.http.h3.Http3TransportFailure
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.PriorityField
import com.ditchoom.http.h3.QpackDecoder
import com.ditchoom.http.h3.QpackDecoderDriver
import com.ditchoom.http.h3.QpackDecoderInstruction
import com.ditchoom.http.h3.QpackDecoderStream
import com.ditchoom.http.h3.QpackEncoderDriver
import com.ditchoom.http.h3.QpackEncoderInstruction
import com.ditchoom.http.h3.QpackFieldSectionCodec
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.QpackInstructionReader
import com.ditchoom.http.h3.QpackStream
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.ReceivedSection
import com.ditchoom.http.h3.RequestNotSent
import com.ditchoom.http.h3.RequestsInFlight
import com.ditchoom.http.h3.ResetWhy
import com.ditchoom.http.h3.SettingsReceived
import com.ditchoom.http.h3.StreamFrames
import com.ditchoom.http.h3.Waiting
import com.ditchoom.http.h3.WaitingFor
import com.ditchoom.http.h3.abandonIfStalled
import com.ditchoom.http.h3.abandonStalledStream
import com.ditchoom.http.h3.addQpackTo
import com.ditchoom.http.h3.alreadyGone
import com.ditchoom.http.h3.checkFieldSectionSendable
import com.ditchoom.http.h3.endOnOurBug
import com.ditchoom.http.h3.isMalformedInput
import com.ditchoom.http.h3.loweringFrom
import com.ditchoom.http.h3.rejectIfReservedHttp2Frame
import com.ditchoom.http.h3.requestAnswered
import com.ditchoom.http.h3.requestStarted
import com.ditchoom.http.h3.resetQuietly
import com.ditchoom.http.h3.server.Http3PromisedRequest
import com.ditchoom.http.h3.server.Http3ServerConnection
import com.ditchoom.http.h3.server.Http3ServerPush
import com.ditchoom.http.h3.tell
import com.ditchoom.http.h3.toHttp3StreamId
import com.ditchoom.http.h3.typed
import com.ditchoom.http.h3.webtransport.PeerTransport
import com.ditchoom.http.h3.webtransport.ReliableReset
import com.ditchoom.http.h3.webtransport.SettingsSender
import com.ditchoom.http.h3.webtransport.StreamRouted
import com.ditchoom.http.h3.webtransport.WebTransportAdvertisement
import com.ditchoom.http.h3.webtransport.WebTransportConnect
import com.ditchoom.http.h3.webtransport.WebTransportEndpoint
import com.ditchoom.http.h3.webtransport.WebTransportPeer
import com.ditchoom.http.h3.webtransport.WebTransportPeerSupport
import com.ditchoom.http.h3.webtransport.WebTransportRequest
import com.ditchoom.http.h3.webtransport.WebTransportRouting
import com.ditchoom.http.h3.webtransport.WebTransportSession
import com.ditchoom.http.h3.webtransport.WebTransportStreamRouter
import com.ditchoom.http.h3.webtransport.WebTransportWire
import com.ditchoom.http.h3.webtransport.trySend
import com.ditchoom.http.h3.wireType
import com.ditchoom.io.IoDsl
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamPriority
import com.ditchoom.quic.handleStreams
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.call.Interceptors
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OpenCall
import com.ditchoom.transport.OpenKind
import com.ditchoom.transport.OpenTarget
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract
import kotlin.time.Duration

/** These settings, sent by [sender], judged against the local and peer transport (see [WebTransportPeer.evaluate]). */
internal fun Http3Settings.webTransport(
    sender: SettingsSender,
    local: ReliableReset,
    peer: PeerTransport,
): WebTransportPeerSupport = WebTransportPeer.evaluate(entries, sender, local, peer)

/**
 * Validate a peer SETTINGS frame's [entries] (RFC 9114 §7.2.4.1) and wrap them in an [Http3Settings].
 *
 * Three violations are a connection error of type H3_SETTINGS_ERROR: an `H3_DATAGRAM` above 1 (RFC 9297 §2.1.1), a **duplicate** setting identifier
 * ("The same setting identifier MUST NOT occur more than once") and a **reserved HTTP/2** identifier
 * ([Http3SettingId.RESERVED_HTTP2_IDS]). GREASE identifiers (`0x1f * N + 0x21`) and any other unknown
 * identifier are legal and ignored — [Http3Settings] simply doesn't surface them. Throws
 * [Http3StreamException] with [Http3ErrorCode.SETTINGS_ERROR] on a violation.
 */
internal fun validatePeerSettings(entries: List<Http3Setting>): Http3Settings {
    val seen = HashSet<Long>(entries.size)
    for (entry in entries) {
        if (entry.identifier in Http3SettingId.RESERVED_HTTP2_IDS) {
            throw Http3StreamException(Http3Violation.ReservedHttp2Setting(entry.identifier))
        }
        if (!seen.add(entry.identifier)) {
            throw Http3StreamException(Http3Violation.DuplicateSetting(entry.identifier))
        }
        // RFC 9297 §2.1.1: SETTINGS_H3_DATAGRAM is 0 or 1; any other value terminates the connection.
        if (entry.identifier == Http3SettingId.H3_DATAGRAM && entry.value > 1L) {
            throw Http3StreamException(Http3Violation.DatagramSettingOutOfRange(entry.value))
        }
    }
    return Http3Settings(entries)
}

/**
 * A bootstrapped HTTP/3 client connection over a QUIC connection (RFC 9114 §3.2).
 *
 * Bootstrapping opens the three client-initiated unidirectional streams HTTP/3 requires —
 * the control stream (carrying the client's SETTINGS as its first frame, RFC 9114 §6.2.1)
 * and the QPACK encoder/decoder streams (RFC 9204 §4.2) — and handles every stream the peer
 * opens, reading each one's type prefix and dispatching it. The peer's control stream resolves
 * [peerSettings].
 *
 * The connection's lifetime is the block it is handed to ([connectHttp3]):
 * the control/QPACK streams stay open (sending FIN on the control stream is a protocol error),
 * and the QUIC connection closes when the block returns.
 *
 * QPACK is fully dynamic (RFC 9204): the client advertises a non-zero `QPACK_MAX_TABLE_CAPACITY` /
 * `QPACK_BLOCKED_STREAMS`, decodes the peer's dynamically-compressed responses via a [QpackDecoderDriver]
 * fed by the peer's encoder stream (blocking on the Required Insert Count when needed), and — once
 * the peer's SETTINGS reveal a usable table — compresses its own requests via a [QpackEncoderDriver] that
 * inserts on the client encoder stream. Acks flow on the client decoder stream. Against a capacity-0
 * peer (or before SETTINGS arrive) the encoder degrades to static/literal, which is always legal.
 *
 * This is the bootstrap half of HTTP/3; request/response (bidi HEADERS+DATA) is layered on
 * top separately.
 */
class Http3Connection private constructor(
    private val scope: CoroutineScope,
    internal val link: QuicLink,
    internal val config: TransportConfig,
    private val controlStream: H3Stream,
    private val qpackEncoderStream: H3Stream,
    private val qpackDecoderStream: H3Stream,
    // The maximum Push ID the client allows the server to use (RFC 9114 §7.2.7), or -1 when server
    // push is disabled. When >= 0 a MAX_PUSH_ID frame is sent at bootstrap and the server may push
    // ids 0..maxPushId; when -1 no MAX_PUSH_ID is sent and any PUSH_PROMISE / push stream is an
    // H3_ID_ERROR connection violation (RFC 9114 §7.2.5 / §4.6).
    private val maxPushId: Long,
    // Whether server streams naming a WebTransport session are routed to it (draft-ietf-webtrans-http3-17 §4).
    private val webTransport: WebTransportRouting,
) {
    private val pool: BufferPool = link.pool

    // The requests in flight: a graceful end waits for them, and a close that did not wait lists them as unfinished.
    private val flights = RequestsInFlight()

    // What the QUIC connection's close asks of this connection: stop taking requests, then wait for the ones in flight.
    private val layer = Http3Layer(flights, webTransport) { flights.refuseNew() }

    /**
     * The [BufferFactory] this connection allocates from: the QUIC connection's own, whose memory a stream
     * write hands QUIC in place. Allocate request bodies from here, paired with `use { }`.
     */
    val bufferFactory: BufferFactory get() = link.bufferFactory

    private val peerSettingsDeferred = CompletableDeferred<Http3Settings>()
    private val _goAway = MutableStateFlow<Long?>(null)
    private val connectionErrorDeferred = CompletableDeferred<Http3StreamException>()

    // --- Server push (RFC 9114 §4.6) ---
    // pushEntries correlates a PUSH_PROMISE (promise half, on a request stream) with its push stream
    // (response half), which may arrive in either order. Each entry's responseDeferred is completed
    // by whichever push stream carries the matching Push ID. A push is emitted to `pushes` as soon as
    // its promise is seen. Both halves and cancellation are serialized by pushMutex.
    // RFC 9114 §6.2 / RFC 9204 §4.2: one control and one of each QPACK stream per peer. Every later
    // one is a connection error — see CriticalStreamGuard for what a duplicate actually breaks.
    private val criticalStreams = CriticalStreamGuard()

    private val pushMutex = Mutex()
    private val pushEntries = mutableMapOf<Long, PushEntry>()
    private val pushChannel = Channel<Http3ServerPush>(Channel.UNLIMITED)
    private val controlStreamWriteMutex = Mutex()

    // The live push-id limit (RFC 9114 §7.2.7). Starts at the advertised maxPushId and is re-issued
    // upward (never down) as pushes are observed, so the server keeps a rolling window of credit
    // rather than a hard lifetime cap of maxPushId+1 pushes. -1 when push is disabled. Guarded by pushMutex.
    @Volatile
    private var currentMaxPushId: Long = maxPushId

    private class PushEntry {
        val responseDeferred = CompletableDeferred<Http3Response>()

        // The method the PUSH_PROMISE named. A push stream may arrive first, but the application only gets the response
        // through the promise, so the method is set by the time anything asks for it (the response's content bound).
        @Volatile
        lateinit var promisedMethod: String

        /** Whether the application took the pushed response, or the connection ended first and its buffers went back. */
        val taking = AtomicInt(UNTAKEN)
        var promised = false

        @Volatile
        var pushStream: H3Stream? = null

        @Volatile
        var cancelled = false
    }

    /**
     * Server pushes (RFC 9114 §4.6), each emitted when its PUSH_PROMISE is received. Empty unless
     * push was enabled at [bootstrap] (a non-negative `maxPushId`). Consume an [Http3ServerPush] by
     * awaiting [Http3ServerPush.response] (then reading/closing it) or declining via
     * [Http3ServerPush.cancel]. The flow completes when the connection closes.
     */
    val pushes: Flow<Http3ServerPush> get() = pushChannel.receiveAsFlow()

    @Volatile
    private var connectionErrorOrNull: Http3StreamException? = null

    /**
     * The first fatal connection-level protocol error detected on a critical stream (the peer's
     * control stream — RFC 9114 §8), or null if none. Carries the [Http3ErrorCode] the endpoint
     * would put on a CONNECTION_CLOSE. Once non-null the connection is unusable: a [request]
     * issued after it fails with this very exception, so a caller that
     * did not check first still learns the recorded reason rather than a transport close. See
     * [awaitConnectionError] to suspend until one occurs.
     */
    val connectionError: Http3StreamException? get() = connectionErrorOrNull

    /**
     * Suspends until a fatal connection-level protocol error is detected, then returns it. A connection that ends
     * without one never completes this: use [awaitEnd] to wait for either.
     */
    suspend fun awaitConnectionError(): Http3StreamException = connectionErrorDeferred.await()

    /** Suspends until the connection ends, as a protocol error this endpoint detected or as the transport's own end. */
    suspend fun awaitEnd(): Http3ConnectionEnd =
        coroutineScope {
            val transportEnd = async { link.awaitEnd() }
            select {
                connectionErrorDeferred.onAwait { error ->
                    transportEnd.cancel()
                    Http3ConnectionEnd.ProtocolError(error)
                }
                transportEnd.onAwait { end ->
                    connectionErrorOrNull?.let { Http3ConnectionEnd.ProtocolError(it) } ?: Http3ConnectionEnd.Ended(end)
                }
            }
        }

    // --- QPACK (RFC 9204) ---
    // Our decoder is live from bootstrap (the peer's encoder stream populates it; it decodes responses
    // — static RIC=0 sections too). Our encoder is created only once the peer's SETTINGS reveal a
    // non-zero QPACK_MAX_TABLE_CAPACITY; until then (and against a capacity-0 peer) requests encode
    // statically. The write mutexes serialize bytes on each single-writer QPACK uni stream, since
    // multiple coroutines (the router + per-request encodes/decodes) emit on them concurrently.
    private val decoderAcks =
        object : QpackDecoderStream() {
            override suspend fun write(instruction: QpackDecoderInstruction) = writeDecoderInstruction(instruction)
        }
    private val decoder =
        QpackDecoderDriver(
            QpackDecoder(QPACK_MAX_TABLE_CAPACITY, DEFAULT_MAX_FIELD_SECTION_SIZE, QPACK_BLOCKED_STREAMS),
            decoderAcks,
            link.watch,
        ) { Http3TransportException(Http3TransportFailure.Gone.ConnectionEnded(link.awaitEnd())) }

    // The peer's SETTINGS_MAX_FIELD_SECTION_SIZE (RFC 9114 §4.2.2) once its SETTINGS arrived; until then, or when it
    // names none, what it will take is unbounded.
    @Volatile
    private var peerFieldSectionLimit: Long = Long.MAX_VALUE

    @Volatile
    private var encoder: QpackEncoderDriver? = null
    private val encoderStreamWriteMutex = Mutex()
    // No decoderStreamWriteMutex: [decoderAcks] owns that stream's lock, together with the
    // acknowledgment accounting that has to be ordered with its writes.

    /**
     * The last client-initiated stream id the peer will process, from a server GOAWAY frame
     * (RFC 9114 §7.2.6), or null until one is received. Once non-null, callers should stop
     * issuing [request]s — the server is shutting the connection down gracefully. Holds the
     * lowest id seen across repeated GOAWAYs (ids are non-increasing).
     */
    val goAway: StateFlow<Long?> get() = _goAway.asStateFlow()

    /**
     * Suspends until the peer's control stream has delivered its SETTINGS frame (RFC 9114
     * §7.2.4), then returns the parsed [Http3Settings]. Throws [Http3StreamException] if the
     * connection closes, or the control stream errors, before SETTINGS arrive — or whatever
     * the first frame was, if it wasn't SETTINGS (a protocol violation).
     */
    suspend fun peerSettings(): Http3Settings = peerSettingsDeferred.await()

    /**
     * Issues an HTTP/3 request on a fresh client-initiated bidirectional stream (RFC 9114 §4.1)
     * and returns once the response's HEADERS frame has been read and decoded; the body streams
     * lazily via the returned [Http3Response].
     *
     * Sends the request HEADERS frame (pseudo-headers first, QPACK static-table-only), then
     * [Http3Request.body] as DATA frames of at most 16 KiB, the send-side FIN (half-close) with the
     * last of them, so the read side stays open for the response. Deliberately does **not** wait on
     * [peerSettings] — a plain request depends on no peer setting.
     *
     * The caller must [Http3Response.close] the response (or consume it via
     * [Http3Response.body] `retainAll` or `readAll` then close) to release stream-reader buffers.
     */
    suspend fun request(request: Http3Request): Http3Response {
        val chain = config.interceptorChain
        // No interceptor: the request itself, with no wrapper and no extra suspension.
        if (chain === Interceptors.None) return send(request)
        val open = RequestOpen(request.body) { send(request) }
        val call =
            OpenCall(
                OpenKind.Request,
                OpenTarget.Named("${request.method} ${request.authority}${request.path}"),
                replaySafety(request.method, request.headers),
            )
        return open.unwrap(open.through(chain, call))
    }

    private suspend fun send(request: Http3Request): Http3Response {
        val body = request.body
        val stream =
            openRequestStream(
                request.method,
                request.scheme,
                request.authority,
                request.path,
                request.headers,
                when (body) {
                    RequestBody.None -> SendEnd.Finish
                    is RequestBody.Bytes -> SendEnd.More
                },
            )
        return inFlight(stream) {
            if (body is RequestBody.Bytes) {
                cancelOnThrow(stream) { Http3StreamWriter.writeBody(stream, body.content, Http3DataPiece(), SendEnd.Finish) }
            }
            readResponse(stream, request.method.token)
        }
    }

    /**
     * As [request], with the Priority header (RFC 9218 §5) asking the server to send the response as [priority] says. The header
     * is left out when [priority] is [StreamPriority.Default], which is what a server assumes of a request without one. Change it
     * later with [Http3Response.reprioritize].
     */
    suspend fun request(
        request: Http3Request,
        priority: StreamPriority,
    ): Http3Response {
        val field = PriorityField.serialize(priority)
        if (field.isEmpty()) return request(request)
        return request(request.withHeaders(withPriority(request.headers, field)))
    }

    /**
     * Sends PRIORITY_UPDATE (RFC 9218 §7.1) for the request on [stream] and schedules our own sends on it the same way: the
     * server answers the request with [priority] from here on. The frame carries the whole priority, so a half left at its
     * default is written out.
     */
    private suspend fun reprioritizeRequest(
        stream: H3Stream,
        priority: StreamPriority,
    ) {
        stream.reprioritize(priority)
        val text = PriorityField.serialize(priority)
        val value = pool.allocate(maxOf(text.length, 1).bytes)
        try {
            value.writeText(text, Utf8.Strict)
            value.resetForRead()
            writeControlFrame(Http3Frame.PriorityUpdateRequest(stream.streamId.id, value))
        } finally {
            value.freeIfNeeded()
        }
    }

    /**
     * Streaming-body variant of [request]: writes the request HEADERS, then hands an
     * [Http3RequestBody] to [body] so the caller can write the request body as one or more DATA
     * frames (e.g. a large upload, or a body produced incrementally), and finally FINs the send
     * side and reads the response. Pseudo-headers are sent first (RFC 9114 §4.3.1), exactly as in
     * the buffered overload.
     */
    suspend fun request(
        method: Method,
        authority: Authority,
        path: RequestTarget,
        scheme: Scheme = Scheme.Https,
        headers: Fields = Fields.Empty,
        body: suspend Http3RequestBody.() -> Unit,
    ): Http3Response {
        val chain = config.interceptorChain
        if (chain === Interceptors.None) return send(method, authority, path, scheme, headers, body)
        val open = RequestOpen(RequestBody.None) { send(method, authority, path, scheme, headers, body) }
        // A body written in pieces by a function cannot be known to be written twice: only a request that never left is sent again.
        return open.unwrap(
            open.through(chain, OpenCall(OpenKind.Request, OpenTarget.Named("$method $authority$path"), ReplaySafety.Unsafe)),
        )
    }

    private suspend fun send(
        method: Method,
        authority: Authority,
        path: RequestTarget,
        scheme: Scheme,
        headers: Fields,
        body: suspend Http3RequestBody.() -> Unit,
    ): Http3Response {
        val stream = openRequestStream(method, scheme, authority, path, headers, SendEnd.More)
        return inFlight(stream) {
            cancelOnThrow(stream) { Http3RequestBody(stream).body() }
            stream.finish()
            readResponse(stream, method.token)
        }
    }

    /**
     * Runs [exchange], a request on [stream]; the request stays in flight until its response is closed, and leaves flight when
     * [exchange] ends without one.
     */
    private suspend inline fun inFlight(
        stream: H3Stream,
        exchange: () -> Http3Response,
    ): Http3Response =
        try {
            exchange()
        } catch (t: Throwable) {
            stream.leaveFlight()
            throw t
        }

    /**
     * Runs [write], a request body going out on [stream]; when it throws, or its coroutine is cancelled, the request is
     * reset (RFC 9114 §4.1): RESET_STREAM and STOP_SENDING with `H3_INTERNAL_ERROR` for a throw and
     * `H3_REQUEST_CANCELLED` for a cancel, so the server never sees a FIN that makes the cut body look complete, and the stream's
     * response direction is let go. The caller gets what [write] threw; the connection and its other requests go on.
     */
    private suspend inline fun cancelOnThrow(
        stream: H3Stream,
        write: () -> Unit,
    ) {
        try {
            write()
        } catch (t: Throwable) {
            val cancelled = t is CancellationException
            val code = if (cancelled) Http3ErrorCode.REQUEST_CANCELLED else Http3ErrorCode.INTERNAL_ERROR
            val why = if (cancelled) ResetWhy.Cancelled else ResetWhy.HandlerFailed
            withContext(NonCancellable) { stream.resetQuietly(code, why) }
            throw t
        }
    }

    /**
     * Opens a WebTransport session (RFC 9220 Extended CONNECT, draft-ietf-webtrans-http3) as [request] asks and runs
     * [block] with the session as its receiver; the session is closed when [block] ends, cleanly after a return. Answers
     * [block]'s value with the session's facts, or why no session was established, in which case [block] did not run; what
     * [block] throws ends the session and reaches the caller. Waits for the server's SETTINGS first, within the connection's
     * read deadline.
     */
    @OptIn(ExperimentalContracts::class)
    suspend fun <R> connectWebTransport(
        request: WebTransportRequest,
        block: @IoDsl suspend WebTransportSession.() -> R,
    ): WebTransportConnect<R> {
        contract { callsInPlace(block, InvocationKind.AT_MOST_ONCE) }
        val chain = config.interceptorChain
        if (chain === Interceptors.None) return webTransportClient().connect(request, block)
        return SessionOpen { webTransportClient().connect(request, block) }.through(chain, sessionCall(request))
    }

    /**
     * Opens a WebTransport session as [request] asks and answers it, or why none was established. The caller closes the
     * session; it ends with the connection at the latest. The scope form, [connectWebTransport] with a block, closes it.
     */
    @InternalSocketApi
    suspend fun connectWebTransport(request: WebTransportRequest): WebTransportConnect<WebTransportSession> {
        val chain = config.interceptorChain
        if (chain === Interceptors.None) return webTransportClient().connect(request, scope)
        return SessionOpen { webTransportClient().connect(request, scope) }.through(chain, sessionCall(request))
    }

    /** A CONNECT that made no session changed nothing at the server, so it is safe to send again. */
    private fun sessionCall(request: WebTransportRequest) =
        OpenCall(OpenKind.SessionOpen, OpenTarget.Named("webtransport ${request.authority}${request.path}"), ReplaySafety.Safe)

    private fun webTransportClient(): WebTransportClient =
        when (val wt = webTransport) {
            WebTransportRouting.Off -> WebTransportClient.Off
            is WebTransportRouting.On -> WebTransportClient.On(this, wt.endpoint)
        }

    /** Whether the server has sent GOAWAY. */
    internal val goingAway: Boolean get() = _goAway.value != null || !flights.accepting

    /** The server's SETTINGS within the read deadline, or why there are none. */
    internal suspend fun awaitPeerSettings(): PeerSettingsSeen {
        if (!peerSettingsDeferred.isCompleted) link.watch.tell { Waiting(it, WaitingFor.PeerSettings, config.readPolicy.toDuration()) }
        return peerSettingsSeen()
    }

    private suspend fun peerSettingsSeen(): PeerSettingsSeen =
        try {
            withTimeoutOrNull(config.readPolicy.toDuration()) { PeerSettingsSeen.Got(peerSettings()) } ?: PeerSettingsSeen.DeadlinePassed
        } catch (_: Http3StreamException) {
            PeerSettingsSeen.ConnectionEnded
        }

    /** Closes the connection for [violation], the server's. */
    internal suspend fun abortFor(violation: Http3Violation) = abortConnection(Http3StreamException(violation))

    /** Raises the violation that keeps [fields] from being sent as a request, if one does. */
    internal fun checkRequestSendable(fields: List<QpackHeaderField>) {
        refuseIfAborted()
        checkSendable(fields, Fields.Empty)
    }

    // A request the peer would refuse, for what it holds or for its size, is not sent; the observer is told why first.
    // [head] is its pseudo-header fields, [fields] the rest, read as the bytes they are.
    private fun checkSendable(
        head: List<QpackHeaderField>,
        fields: Fields,
    ) {
        try {
            Http3MessageRules.checkSendable(head, fields, request = true)
            checkFieldSectionSendable(head, fields, peerFieldSectionLimit)
        } catch (refused: Http3StreamException) {
            link.watch.tell { RequestNotSent(it, refused.violation) }
            throw refused
        }
    }

    /** Writes [fields] as the HEADERS of the request on [stream], which stays open for what follows. */
    internal suspend fun writeRequestHead(
        stream: H3Stream,
        fields: List<QpackHeaderField>,
    ) {
        writeHeadersFrame(stream, fields, Fields.Empty, SendEnd.More)
        link.watch.requestStarted(H3Role.Client, stream, fields, Fields.Empty)
    }

    /**
     * Reads the final response head of a CONNECT on [stream] with [reader]: its status and fields other than pseudo-headers.
     * Interim responses are skipped; a frame out of place or a field section HTTP/3 refuses raises its violation.
     */
    internal suspend fun readConnectHead(
        stream: H3Stream,
        reader: Http3StreamReader,
    ): ConnectHead {
        while (true) {
            when (val frame = reader.nextFrame(config.readPolicy.toDuration())) {
                null -> throw Http3StreamException(Http3Violation.StreamEndedBeforeHeaders(Http3FrameContext.BEFORE_RESPONSE_HEADERS))
                is Http3Frame.Headers -> {
                    // A CONNECT's head is read as text (WebTransport's, rare): its arena is the heap's, and nothing holds it.
                    val decoded =
                        decoder.decodeSection(
                            frame.encodedFieldSection,
                            stream.streamId.toHttp3StreamId(),
                            pool,
                            BufferFactory.managed(),
                            reader,
                        )
                    val status = parseStatus(decoded)
                    Http3MessageRules.response(decoded, status, "CONNECT")
                    if (status in 100..199) {
                        decoded.release()
                        continue
                    }
                    link.watch.requestAnswered(H3Role.Client, stream, status)
                    return ConnectHead(status, decoded.regularAsList())
                }
                is Http3Frame.Unknown -> frame.rejectIfReservedHttp2Frame()
                else ->
                    throw Http3StreamException(Http3Violation.UnexpectedFrame(frame.wireType, Http3FrameContext.BEFORE_RESPONSE_HEADERS))
            }
        }
    }

    /** Reacts to [error], raised reading the head on [stream], as a response's would be. */
    internal suspend fun reactToConnectError(
        stream: H3Stream,
        error: Http3StreamException,
    ) = reactToResponseError(stream, error)

    /**
     * Refuse to open a stream on a connection this endpoint has already aborted.
     *
     * Once [abortConnection] has recorded a violation the connection is unusable; a fresh [request]
     * that tried anyway would fail *late*, as the connection's end from the stream open, rather than
     * with the violation this endpoint already holds. Failing with
     * [connectionError] itself is what lets a caller tell "the peer sent a malformed QPACK instruction"
     * from "the network went away". [Http3ServerConnection] has the same arm.
     */
    private fun refuseIfAborted() {
        connectionErrorOrNull?.let { throw it }
    }

    /**
     * Encode [head] then [fields] as a HEADERS field section (dynamic encoder when available) and write the frame. The static
     * codec reads [fields] as the bytes they are; only the dynamic table, which keys its entries by text, makes Strings of them.
     */
    private suspend fun writeHeadersFrame(
        stream: H3Stream,
        head: List<QpackHeaderField>,
        fields: Fields,
        end: SendEnd = SendEnd.More,
    ) {
        val activeEncoder = encoder
        val sectionBuffer =
            if (activeEncoder != null) {
                val all =
                    ArrayList<QpackHeaderField>(head.size + fields.size).also {
                        it.addAll(head)
                        fields.addQpackTo(it)
                    }
                activeEncoder.encodeSection(all, stream.streamId.toHttp3StreamId(), pool)
            } else {
                val sectionSize = QpackFieldSectionCodec.wireSizeOf(head, fields)
                pool.allocate(sectionSize.bytes).also {
                    QpackFieldSectionCodec.encodeWith(it, head, fields)
                    it.resetForRead()
                }
            }
        try {
            Http3StreamWriter.writeFrame(stream, Http3Frame.Headers(sectionBuffer), end)
        } finally {
            sectionBuffer.freeIfNeeded()
        }
    }

    /** Open a client bidi stream and write the request HEADERS frame (pseudo-headers first). */
    private suspend fun openRequestStream(
        method: Method,
        scheme: Scheme,
        authority: Authority,
        path: RequestTarget,
        headers: Fields,
        end: SendEnd,
    ): H3Stream {
        refuseIfAborted()
        val head =
            ArrayList<QpackHeaderField>(PSEUDO_FIELDS).also {
                it.add(QpackHeaderField(":method", method.token))
                it.add(QpackHeaderField(":scheme", scheme.text))
                it.add(QpackHeaderField(":authority", authority.text))
                it.add(QpackHeaderField(":path", path.text))
            }
        // No stream is opened for a request the peer would refuse.
        checkSendable(head, headers)
        if (!flights.accepting) throw closing()
        val stream = link.openStream()
        if (!stream.joinFlight(flights)) {
            // This connection began to end between the check and the open: nothing of the request went out.
            stream.resetQuietly(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled)
            throw closing()
        }
        try {
            writeHeadersFrame(stream, head, headers, end)
            stream.flightSent()
            link.watch.requestStarted(H3Role.Client, stream, head, headers)
        } catch (t: Throwable) {
            stream.leaveFlight()
            throw t
        }
        return stream
    }

    /** A block over this connection ended: the requests still in flight are cut, as QUIC cuts the streams a block left open. */
    internal suspend fun cutRequestsInFlight() = flights.cutAll(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled)

    /** What a request answers when this connection is closing: the connection's end, by this side, with no error. */
    private fun closing() =
        Http3TransportException(Http3TransportFailure.Gone.ConnectionEnded(QuicConnectionEnd.ByASide.ByLocal(QuicError.NoError)))

    /**
     * Ends this connection [how] and answers what it left undelivered: [Shutdown.Graceful] takes no new request, waits for the
     * ones in flight (until its limit), and closes the QUIC connection; [Shutdown.Immediate] closes it at once. The report lists
     * the requests that had not ended as [Http3Unfinished], beside the connection's own [com.ditchoom.quic.QuicUnfinished]. A
     * close of a connection that ended, or is ending, is one close: a later call answers the same report. The connection's owner
     * ends it the same way.
     */
    suspend fun close(how: Shutdown = Shutdown.Graceful()): ShutdownReport = link.connection.close(how)

    /** Read a response off a request [stream]: the first HEADERS frame gives status + headers; body streams. */
    private suspend fun readResponse(
        stream: H3Stream,
        requestMethod: String,
    ): Http3Response {
        val reader = Http3StreamReader(stream, StreamFrames.Message)
        // PUSH_PROMISE on a request stream is decoded against this stream's id (RFC 9204 stream context).
        val onPushPromise: suspend (Http3Frame.PushPromise) -> Unit = { onPushPromiseFrame(it, stream.streamId.toHttp3StreamId(), reader) }
        try {
            return readResponseHead(
                stream,
                reader,
                onPushPromise,
            ) { fields, status -> Http3MessageRules.response(fields, status, requestMethod) }
        } catch (t: Throwable) {
            reader.release()
            if (t is Http3StreamException) reactToResponseError(stream, t)
            throw t
        }
    }

    /**
     * Reads frames off [reader] until the response's first HEADERS frame, then builds the
     * [Http3Response] (carrying [onPushPromise] for body-interleaved promises). PUSH_PROMISE frames
     * before the HEADERS are routed to [onPushPromise]; null (a push stream) rejects them as
     * H3_FRAME_UNEXPECTED. Does no cleanup — the caller's try/finally owns reader/stream lifetime.
     */
    private suspend fun readResponseHead(
        stream: H3Stream,
        reader: Http3StreamReader,
        onPushPromise: (suspend (Http3Frame.PushPromise) -> Unit)?,
        boundOf: (ReceivedSection, Int) -> BodyBound,
    ): Http3Response {
        while (true) {
            when (val frame = reader.nextFrame(config.readPolicy.toDuration())) {
                // Stream ended before the response message began (RFC 9114 §4.1).
                null ->
                    throw Http3StreamException(
                        Http3Violation.StreamEndedBeforeHeaders(Http3FrameContext.BEFORE_RESPONSE_HEADERS),
                    )
                is Http3Frame.Headers -> {
                    val streamId = stream.streamId.toHttp3StreamId()
                    val decoded = decoder.decodeSection(frame.encodedFieldSection, streamId, pool, link.bufferFactory, reader)
                    val status = decoded.releasingOnFailure { parseStatus(decoded) }
                    // An interim response (1xx, §4.1) precedes the final one on the stream: the final one is the response.
                    val bound = boundOf(decoded, status)
                    if (status in 100..199) {
                        decoded.release()
                        continue
                    }
                    link.watch.requestAnswered(H3Role.Client, stream, status)
                    // Trailers (a later field section on this stream) decode through the same decoder.
                    return Http3Response(
                        Status(status),
                        decoded.fields,
                        stream,
                        reader,
                        config.readPolicy.toDuration(),
                        onPushPromise,
                        { trailerSection -> decoder.decodeSection(trailerSection, streamId, pool, link.bufferFactory, reader) },
                        bound,
                        { violation -> reactToResponseError(stream, violation) },
                        // A pushed response's priority is the server's: only a request has a priority the client may change.
                        if (onPushPromise != null) {
                            { priority -> reprioritizeRequest(stream, priority) }
                        } else {
                            { _ -> }
                        },
                        link.bufferFactory,
                    )
                }
                // PUSH_PROMISE may appear on a request stream before/among the response frames
                // (RFC 9114 §7.2.5): register the promise + emit the push, then keep reading. On a
                // push stream (onPushPromise == null) it is an invalid sequence (§7.2.5).
                is Http3Frame.PushPromise ->
                    (
                        onPushPromise ?: throw Http3StreamException(
                            Http3Violation.UnexpectedFrame(Http3FrameType.PUSH_PROMISE, Http3FrameContext.PUSH_STREAM),
                        )
                    )(frame)
                // GREASE/unknown frame types are ignored (RFC 9114 §9); a reserved HTTP/2 type is
                // FRAME_UNEXPECTED.
                is Http3Frame.Unknown -> frame.rejectIfReservedHttp2Frame()
                // Any other frame before the response's first HEADERS — DATA, SETTINGS, GOAWAY,
                // … — is an invalid sequence on a request stream: H3_FRAME_UNEXPECTED (§4.1).
                else ->
                    throw Http3StreamException(
                        Http3Violation.UnexpectedFrame(frame.wireType, Http3FrameContext.BEFORE_RESPONSE_HEADERS),
                    )
            }
        }
    }

    /**
     * React to a violation detected while reading a response, per its scope (RFC 9114 §8): an
     * invalid frame *sequence* ([Http3ErrorCode.FRAME_UNEXPECTED]) is a connection error, so the
     * whole connection is [aborted][abortConnection]; a malformed *message*
     * ([Http3ErrorCode.MESSAGE_ERROR]) is stream-scoped (§4.1.2), so only this request stream is
     * reset. Other errors (a clean [Http3ErrorCode.REQUEST_INCOMPLETE], a peer reset) need no action.
     *
     * A malformed frame ([Http3ErrorCode.FRAME_ERROR], RFC 9114 §7.1) and a QPACK field-section decode
     * failure ([Http3ErrorCode.QPACK_DECOMPRESSION_FAILED], RFC 9204 §2.2) are both *connection* errors —
     * the QPACK case irrecoverably because the dynamic table state desynchronizes — so they abort too.
     */
    private suspend fun reactToResponseError(
        stream: H3Stream,
        error: Http3StreamException,
    ) {
        when (error.errorCode) {
            Http3ErrorCode.FRAME_UNEXPECTED,
            Http3ErrorCode.FRAME_ERROR,
            Http3ErrorCode.QPACK_DECOMPRESSION_FAILED,
            -> abortConnection(error)
            Http3ErrorCode.MESSAGE_ERROR -> stream.resetQuietly(Http3ErrorCode.MESSAGE_ERROR, ResetWhy.MessageMalformed(error.violation))
        }
    }

    /**
     * Sink for streaming a request body as DATA frames (RFC 9114 §4.1), handed to the
     * streaming [request] overload. Each [write] emits DATA frames of at most 16 KiB; the
     * framework FINs the stream after the body lambda returns.
     */
    inner class Http3RequestBody internal constructor(
        private val stream: H3Stream,
    ) {
        private val piece = Http3DataPiece()

        /** Send [chunk]'s remaining bytes as DATA frames, from [chunk]'s own memory: it is read in place and never moved. */
        suspend fun write(chunk: ReadBuffer) = Http3StreamWriter.writeBody(stream, chunk, piece, SendEnd.More)
    }

    /** Encode and write one QPACK encoder-stream instruction (RFC 9204 §4.3) on our encoder uni stream. */
    private suspend fun writeEncoderInstruction(instruction: QpackEncoderInstruction) =
        Http3StreamWriter.writeEncoderInstruction(qpackEncoderStream, encoderStreamWriteMutex, instruction)

    /**
     * Encode and write one QPACK decoder-stream instruction (RFC 9204 §4.4) on our decoder uni stream.
     *
     * Decoder instructions (Section-Acknowledgement / Insert-Count-Increment) are pure side effects of
     * decoding a peer header section: this fires from the [decoder]'s callback while we read a response
     * (or, in the server role, a request). It races connection teardown — the decode that triggers the
     * ack can complete just as `close()` tears the connection down, so the write meets the connection's
     * end. A Section-Ack / ICI is moot once the connection is gone (there is no peer to receive it and
     * nothing left to acknowledge), so that one failure is reported as not sent rather than raised. Any
     * other transport failure (the peer stopping the stream) is a live-session fault and propagates.
     */
    private suspend fun writeDecoderInstruction(instruction: QpackDecoderInstruction): DecoderStreamWrite =
        try {
            Http3StreamWriter.writeDecoderInstruction(qpackDecoderStream, instruction)
            DecoderStreamWrite.Sent
        } catch (e: Http3TransportException) {
            if (e.failure !is Http3TransportFailure.Gone.ConnectionEnded) throw e
            // Connection already closed — the ack/ICI is moot, so this is still swallowed rather than
            // propagated (it must not cancel the router). But it is REPORTED, not hidden: the owner
            // decides what an unsent instruction means for its accounting, and "the connection is gone
            // so it does not matter" is a conclusion it can draw only if it is told. Returning Unit
            // here made the swallow indistinguishable from a successful write.
            DecoderStreamWrite.NotSent(DecoderStreamWrite.NotSentReason.ConnectionClosed(e))
        }

    /** [headers] without a Priority field of their own, then [field] as the request's Priority header. */
    private fun withPriority(
        headers: Fields,
        field: String,
    ): Fields {
        val out = FieldList(link.bufferFactory)
        for (i in 0 until headers.size) {
            if (headers.name(i).text == PriorityField.NAME) continue
            out.addBinary(headers.name(i), headers.value(i))
        }
        out.add(FieldName(PriorityField.NAME), field)
        return out
    }

    private fun parseStatus(section: ReceivedSection): Int {
        val raw =
            section.pseudoValue(":status", { it }, { throw Http3StreamException(Http3Violation.StatusPseudoHeaderMissing) })
        // Three digits (§4.3.2): 100..599.
        val code = PseudoRules.statusCode(raw)
        if (code < 0) throw Http3StreamException(Http3Violation.StatusNotNumeric(raw))
        return code
    }

    /**
     * Writes the client's stream-type prefixes and control-stream SETTINGS, then launches the
     * peer-stream router. Run once, by [bootstrap], before the connection is handed out.
     */
    private suspend fun start() {
        writeControlStreamHeader()
        writeStreamType(qpackEncoderStream, Http3StreamType.QPACK_ENCODER)
        writeStreamType(qpackDecoderStream, Http3StreamType.QPACK_DECODER)
        // Enable server push (RFC 9114 §7.2.7): tell the server the highest push id it may use.
        if (maxPushId >= 0) writeControlFrame(Http3Frame.MaxPushId(maxPushId))
        startRouter()
        startEncoderSetup()
        when (val wt = webTransport) {
            WebTransportRouting.Off -> Unit
            is WebTransportRouting.On -> {
                scope.launch { wt.endpoint.routeDatagrams { abortConnection(Http3StreamException(it)) } }
                wt.endpoint.routeEscalations { abortConnection(Http3StreamException(it)) }
            }
        }
    }

    /** Write a frame on the client control stream after its header (MAX_PUSH_ID / CANCEL_PUSH). */
    private suspend fun writeControlFrame(frame: Http3Frame) {
        controlStreamWriteMutex.withLock { Http3StreamWriter.writeFrame(controlStream, frame) }
    }

    /**
     * Once the peer's SETTINGS arrive, create our QPACK encoder sized to the peer's advertised
     * `QPACK_MAX_TABLE_CAPACITY` (capped by ours) and raise its capacity (a Set Dynamic Table Capacity
     * on our encoder stream). A capacity-0 peer leaves [encoder] null — requests then encode statically.
     */
    private fun startEncoderSetup() {
        scope.launch {
            val settings =
                try {
                    peerSettings()
                } catch (_: Http3StreamException) {
                    // SETTINGS never arrived / the connection failed — stay static-only. Our own bug thrown on the
                    // control stream fails peerSettings with that bug, which the connection's scope already fails with.
                    return@launch
                }
            val peerMax = settings.qpackMaxTableCapacity
            if (peerMax <= 0.bytes) return@launch
            val capacity = minOf(QPACK_MAX_TABLE_CAPACITY.bytes, peerMax)
            val newEncoder = QpackEncoderDriver(peerMax, settings.qpackBlockedStreams) { writeEncoderInstruction(it) }
            try {
                newEncoder.setCapacity(capacity)
            } catch (_: Http3TransportException) {
                // The connection ended before the capacity instruction left: there is no connection left
                // to encode for. Escaping would fail the connection's scope with its own close.
                return@launch
            }
            encoder = newEncoder
        }
    }

    /** Control stream: the type prefix `0x00` immediately followed by the SETTINGS frame. */
    private suspend fun writeControlStreamHeader() {
        val entries =
            mutableListOf(
                Http3Setting(Http3SettingId.QPACK_MAX_TABLE_CAPACITY, QPACK_MAX_TABLE_CAPACITY),
                Http3Setting(Http3SettingId.QPACK_BLOCKED_STREAMS, QPACK_BLOCKED_STREAMS),
                Http3Setting(Http3SettingId.MAX_FIELD_SECTION_SIZE, DEFAULT_MAX_FIELD_SECTION_SIZE),
            )
        when (webTransport) {
            WebTransportRouting.Off -> Unit
            is WebTransportRouting.On -> entries += WebTransportAdvertisement.client(WebTransportEndpoint.LocalReliableReset)
        }
        val settings = Http3Frame.Settings(entries)
        Http3StreamWriter.writeStreamType(controlStream, Http3StreamType.CONTROL)
        Http3StreamWriter.writeFrame(controlStream, settings)
    }

    /** Writes a bare unidirectional stream-type prefix (RFC 9114 §6.2) as the stream's first bytes. */
    private suspend fun writeStreamType(
        stream: H3Stream,
        type: Long,
    ) = Http3StreamWriter.writeStreamType(stream, type)

    /**
     * Handles every stream the peer opens with [route] until the connection ends; then no push can arrive, so the
     * pushes flow completes, and a [peerSettings] still waiting learns the connection closed first.
     */
    private fun startRouter() {
        scope.launch {
            try {
                link.handleStreams { stream -> route(stream) }
            } finally {
                pushChannel.close()
                if (!peerSettingsDeferred.isCompleted) {
                    peerSettingsDeferred.completeExceptionally(
                        Http3StreamException(Http3Violation.ConnectionClosedBeforeSettings),
                    )
                }
            }
        }
    }

    /**
     * Reads a peer-initiated stream's unidirectional type prefix and dispatches it. Only the
     * control stream is parsed; QPACK/push/reserved streams are drained so the peer isn't
     * flow-control stalled. A single stream's failure is swallowed — it must not end the
     * connection — and the control handler resolves [peerSettings] on its own error path. A
     * read deadline passing is one such failure, named and told to the peer.
     *
     * Which of these reads carries a deadline is [com.ditchoom.transport.TransportConfig.readPolicy]'s rule,
     * the same on both roles: the *head* of a peer-initiated stream — the uni type prefix, a push
     * stream's Push ID — is bounded, because the peer already owes those
     * bytes; [drain] and the QPACK pumps are not, because those streams are idle by design.
     * [Http3ServerConnection.readStreamType] is the same read on the other role.
     */
    private suspend fun route(stream: H3Stream) {
        // The type prefix and a control stream's frames are read in place by one reader; what it leaves stays with the
        // stream for the QPACK readers.
        val frames = Http3StreamReader(stream)
        // A push stream's handler owns the frame reader and the stream, so the generic finally must not touch them.
        var handlerOwnsStream = false
        try {
            // A server opens no bidirectional stream in HTTP/3 (RFC 9114 §6.1) but WebTransport's (draft-17 §4.3); without
            // WebTransport the limit is 0, and one that arrives anyway is discarded.
            if (!stream.streamId.isUnidirectional) {
                when (val wt = webTransport) {
                    WebTransportRouting.Off -> return
                    is WebTransportRouting.On -> return routeServerBidi(stream, frames, wt.router)
                }
            }
            // The stream's type prefix (RFC 9114 §6.2) under [config]'s read deadline — the head of a
            // peer-initiated stream, the read that waits for what the peer already owes us. Bounded on
            // both roles: without a bound, a peer that opens a unidirectional stream and never says what
            // it is would park this handler for the life of the connection. Its expiry lands in the
            // transport-failure arm below, which names it and tells the peer.
            when (frames.nextVarInt(config.readPolicy.toDuration())) {
                Http3StreamType.CONTROL ->
                    claimCriticalStream(CriticalStreamType.CONTROL) {
                        handleControl(frames)
                    }
                // The peer's QPACK encoder stream drives our decoder's dynamic table (RFC 9204 §4.3).
                Http3StreamType.QPACK_ENCODER ->
                    claimCriticalStream(CriticalStreamType.QPACK_ENCODER) {
                        readPeerEncoderInstructions(stream)
                    }
                // The peer's QPACK decoder stream acks our encoder's inserts/sections (§4.4).
                Http3StreamType.QPACK_DECODER ->
                    claimCriticalStream(CriticalStreamType.QPACK_DECODER) {
                        readPeerDecoderInstructions(stream)
                    }
                // A server-initiated push stream (RFC 9114 §4.6): the handler reads it and parks until
                // the pushed response is consumed, releasing the frame reader + closing the stream itself.
                Http3StreamType.PUSH -> {
                    handlerOwnsStream = true
                    handlePushStream(stream, frames)
                }
                WebTransportWire.WT_UNI_STREAM_TYPE ->
                    when (val wt = webTransport) {
                        WebTransportRouting.Off -> drain(stream)
                        is WebTransportRouting.On -> routed(wt.router.route(stream, frames))
                    }
                // Reserved/GREASE streams carry data we ignore; drain to keep flow control flowing.
                else -> drain(stream)
            }
        } catch (e: Http3StreamException) {
            // One stream erroring must not take down the connection. The control handler has
            // already recorded any SETTINGS failure into peerSettingsDeferred.
        } catch (e: Http3TransportException) {
            // A read deadline passing on the stream's head is named and told to the peer: a peer that opens a
            // stream and says nothing must not be waited on forever. The peer stopping this one stream, or the
            // connection ending under its reader, is the stream's or the connection's own end, not this
            // stream's fault: escaping would fail every sibling handler with it.
            abandonIfStalled(stream, config.readPolicy.toDuration(), e)
        } finally {
            if (!handlerOwnsStream) {
                frames.release()
                stream.close()
            }
        }
    }

    /**
     * A server bidirectional stream with WebTransport on: the 0x41 signal opens a WebTransport stream (draft-17 §4.3), and
     * anything else is a connection error (RFC 9114 §6.1). The signal is the head of the stream, read under the deadline.
     */
    private suspend fun routeServerBidi(
        stream: H3Stream,
        frames: Http3StreamReader,
        router: WebTransportStreamRouter,
    ) {
        when (val first = frames.nextVarInt(config.readPolicy.toDuration())) {
            WebTransportWire.WT_BIDI_STREAM_SIGNAL -> routed(router.route(stream, frames))
            else -> abortConnection(Http3StreamException(Http3Violation.ServerBidiStreamNotWebTransport(first)))
        }
    }

    private suspend fun routed(routed: StreamRouted) {
        when (routed) {
            StreamRouted.Done -> Unit
            is StreamRouted.ConnectionError -> abortConnection(routed.error)
        }
    }

    /**
     * Run [handle] as the reader of this connection's one [type] stream, or abort the connection when
     * the peer has already opened one (RFC 9114 §6.2 / RFC 9204 §4.2 — `H3_STREAM_CREATION_ERROR`).
     *
     * The guard sits here, in front of the handler, rather than inside each handler: what a duplicate
     * breaks is the *single-reader* assumption every one of them is written on, so admitting it and
     * then defending each component separately is strictly more work and more places to get it wrong.
     */
    private suspend fun claimCriticalStream(
        type: CriticalStreamType,
        handle: suspend () -> Unit,
    ) {
        val duplicate = criticalStreams.claim(type)
        if (duplicate != null) return abortConnection(Http3StreamException(duplicate))
        handle()
    }

    /**
     * The reader of this connection's [type] stream saw end-of-stream.
     *
     * RFC 9114 §6.2.1: *"The sender MUST NOT close the control stream, and the receiver MUST NOT request
     * that the sender close the control stream. If either control stream is closed at any point, this
     * MUST be treated as a connection error of type H3_CLOSED_CRITICAL_STREAM."* RFC 9204 §4.2 says the
     * same of the QPACK encoder and decoder streams. A reader that treated the peer's FIN as its
     * ordinary exit would leave the connection running without the stream it depends on, until some
     * later dynamic-table reference failed or blocked with nothing to explain it.
     *
     * Called wherever the FIN is *observed*, not from one place: the pumps and the control handler are
     * genuinely different readers of genuinely different streams, and on a static-only endpoint a
     * critical stream has no pump at all (see [Http3ServerConnection.drainCriticalStream]).
     *
     * Deliberately not [abandonStalledStream]: that names a stall and sends STOP_SENDING, and a stream
     * the peer has already closed neither stalled nor can be asked to stop sending. The report is the
     * CONNECTION_CLOSE [abortConnection] sends.
     *
     * The connection ending under the reader never reaches here: that read raises the connection's
     * end as an [Http3TransportException], which [route] takes as the connection's end (see [CriticalStreamGuard.peerClosed]).
     */
    private suspend fun criticalStreamClosed(type: CriticalStreamType) {
        abortConnection(Http3StreamException(criticalStreams.peerClosed(type)))
    }

    /**
     * Feed the peer's QPACK encoder-stream instructions into our decoder until the stream ends. The
     * encoder stream is critical (RFC 9204 §4.2): a malformed instruction or a table-invariant
     * violation is a *connection* error of type QPACK_ENCODER_STREAM_ERROR, so [abort it][abortConnection]
     * rather than letting [route] swallow it (which would silently leave the decoder table desynced).
     */
    private suspend fun readPeerEncoderInstructions(stream: H3Stream) =
        readCriticalQpackStream(QpackStream.ENCODER) {
            val reader = QpackInstructionReader.encoder(stream, pool)
            while (true) {
                // No deadline, on purpose. config.readPolicy is a *caller-facing* policy — the
                // request/response reads want its 15s default — but this stream is idle by design between
                // the peer's header-block insertions, so arming it here would make ordinary silence look like
                // a failure. Liveness belongs to the connection's idle timeout, which is what the peer
                // control stream a few lines down relies on by reading with no deadline.
                val instruction = reader.next()
                if (instruction == null) {
                    // The peer FINed its encoder stream. Not this pump's ordinary exit — RFC 9204 §4.2 has
                    // no ordinary exit for it: "The sender MUST NOT close either of these streams […]
                    // Closure of either unidirectional stream type MUST be treated as a connection error of
                    // type H3_CLOSED_CRITICAL_STREAM". This stream is the only thing keeping our decoder's
                    // dynamic table equal to the peer's encoder table.
                    criticalStreamClosed(CriticalStreamType.QPACK_ENCODER)
                    break
                }
                decoder.applyEncoderInstruction(instruction)
            }
        }

    /**
     * Feed the peer's QPACK decoder-stream instructions into our encoder until the stream ends. Like the
     * encoder stream, the decoder stream is critical (RFC 9204 §4.2): an error aborts the connection with
     * QPACK_DECODER_STREAM_ERROR.
     */
    private suspend fun readPeerDecoderInstructions(stream: H3Stream) =
        readCriticalQpackStream(QpackStream.DECODER) {
            val reader = QpackInstructionReader.decoder(stream)
            val noInsertsEncoder = QpackEncoderDriver(0.bytes) {}
            while (true) {
                // No deadline, for the same reason as the encoder pump above.
                val instruction = reader.next()
                if (instruction == null) {
                    // §4.2 again, and it names BOTH instruction streams: this one is what acknowledges our
                    // encoder's insertions, so the peer closing it strands every dynamic entry we insert as
                    // un-acknowledged and the encoder eventually stops being able to evict.
                    criticalStreamClosed(CriticalStreamType.QPACK_DECODER)
                    break
                }
                // With no encoder these acknowledge insertions never made: read against a table that holds none, so
                // an increment or a section acknowledgment is the peer's QPACK_DECODER_STREAM_ERROR (RFC 9204 §4.4).
                (encoder ?: noInsertsEncoder).processDecoderInstruction(instruction)
            }
        }

    /**
     * Run a critical QPACK stream reader [body], turning an [Http3StreamException] (the typed QPACK
     * stream error its [QpackInstructionReader] / [QpackDecoderDriver] raises) into a connection abort. A clean
     * end-of-stream returns normally; cancellation propagates.
     */
    private suspend inline fun readCriticalQpackStream(
        qpackStream: QpackStream,
        body: () -> Unit,
    ) {
        try {
            body()
        } catch (e: Http3TransportException) {
            // A pump reads with no deadline, so none can pass; were one to reach this loop, a critical QPACK stream
            // dying must be a typed connection abort (RFC 9204 §4.2), not something the connection survives blind.
            // The connection ending, or the peer stopping the stream, is the router's to take.
            when (e.failure) {
                is Http3TransportFailure.NotNow.ReadDeadlinePassed ->
                    abortConnection(Http3StreamException(Http3Violation.QpackPumpDeadlineExpired(qpackStream, e)))
                is Http3TransportFailure.Gone.ConnectionEnded,
                is Http3TransportFailure.Gone.PeerStopped,
                is Http3TransportFailure.Gone.WriteDeadlinePassed,
                Http3TransportFailure.NotNow.OpenDeadlinePassed,
                is Http3TransportFailure.Gone.ReadingStopped,
                is Http3TransportFailure.ReadRefused,
                is Http3TransportFailure.NotNow.SenderBusy,
                is Http3TransportFailure.NeverThis.TooLarge,
                -> throw e
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Http3StreamException) {
            abortConnection(e)
        }
    }

    /**
     * Reads the peer's control stream and enforces its framing rules (RFC 9114 §6.2.1 / §7.2.4):
     * the first frame MUST be SETTINGS (else [Http3ErrorCode.MISSING_SETTINGS], or
     * [Http3ErrorCode.CLOSED_CRITICAL_STREAM] if the stream ends first); SETTINGS resolves
     * [peerSettings]. Subsequent control frames (GOAWAY, MAX_PUSH_ID, …) are read and acted on or
     * ignored; a duplicate SETTINGS or a request-stream frame (DATA/HEADERS) on the control stream
     * is [Http3ErrorCode.FRAME_UNEXPECTED]. Any violation [aborts the connection][abortConnection].
     */
    private suspend fun handleControl(reader: Http3StreamReader) {
        try {
            when (val first = reader.nextFrame()) {
                // The control stream is critical; the peer ending it before SETTINGS is fatal.
                null ->
                    abortConnection(
                        Http3StreamException(Http3Violation.ControlStreamEndedBeforeSettings),
                    )
                !is Http3Frame.Settings ->
                    abortConnection(
                        Http3StreamException(Http3Violation.FirstControlFrameNotSettings(first.wireType)),
                    )
                else -> {
                    // Reject duplicate / reserved-HTTP/2 setting ids (H3_SETTINGS_ERROR) before
                    // exposing the settings; the throw is caught below and aborts the connection.
                    val peerSettings = validatePeerSettings(first.entries)
                    peerSettings.maxFieldSectionSize?.let { peerFieldSectionLimit = it }
                    link.watch.tell { SettingsReceived(it, H3Role.Client, peerSettings) }
                    peerSettingsDeferred.complete(peerSettings)
                    readControlFrames(reader)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Http3TransportException) {
            // The connection ended with the control stream still open — the connection's close, not a
            // control-stream violation. [route] ends this reader.
            throw e
        } catch (e: Http3StreamException) {
            abortConnection(e)
        } catch (e: Throwable) {
            if (!isMalformedInput(e) && !alreadyGone(e)) {
                // Our own bug, not the peer's control stream: no violation; a waiting peerSettings gets the bug.
                if (!peerSettingsDeferred.isCompleted) peerSettingsDeferred.completeExceptionally(e)
                link.endOnOurBug(scope, e)
            }
            abortConnection(Http3StreamException(Http3Violation.ControlStreamError(e)))
        }
    }

    /**
     * Reads control frames after SETTINGS until end-of-stream, enforcing §7.2.4 frame rules — and
     * treating that end-of-stream as the §6.2.1 connection error it is, rather than as this
     * reader's ordinary exit.
     */
    private suspend fun readControlFrames(reader: Http3StreamReader) {
        while (true) {
            when (val frame = reader.nextFrame()) {
                // The peer closed its control stream. RFC 9114 §6.2.1: "If either control stream is
                // closed at any point, this MUST be treated as a connection error of type
                // H3_CLOSED_CRITICAL_STREAM." Breaking here silently would leave the connection with no
                // way to ever receive a GOAWAY, a CANCEL_PUSH, or any other control frame.
                null -> {
                    criticalStreamClosed(CriticalStreamType.CONTROL)
                    break
                }
                // GOAWAY (RFC 9114 §7.2.6): the server is going away; surface the last processable
                // stream id. Ids are non-increasing across repeated GOAWAYs — keep the lowest.
                is Http3Frame.GoAway -> {
                    val lowest = frame.loweringFrom(_goAway.value ?: Long.MAX_VALUE)
                    _goAway.value = lowest
                    link.watch.tell { GoAwayReceived(it, H3Role.Client, GoAwayId(lowest)) }
                    when (val wt = webTransport) {
                        WebTransportRouting.Off -> Unit
                        is WebTransportRouting.On -> wt.endpoint.connectionGoingAway()
                    }
                }
                // CANCEL_PUSH from the server withdraws a push it promised (RFC 9114 §7.2.3): fail the
                // matching push so an awaiting Http3ServerPush.response() unblocks.
                // A push id above the maximum this client allowed is H3_ID_ERROR; one not yet promised is only reordering (§7.2.3).
                is Http3Frame.CancelPush -> {
                    val allowed = pushMutex.withLock { currentMaxPushId }
                    if (frame.pushId > allowed) throw Http3StreamException(Http3Fault.CancelPushAboveAllowed(frame.pushId, allowed))
                    onServerCancelPush(frame.pushId)
                }
                // PRIORITY_UPDATE is client→server only (RFC 9218 §7.1).
                is Http3Frame.PriorityUpdateRequest, is Http3Frame.PriorityUpdatePush ->
                    throw Http3StreamException(Http3Violation.PriorityUpdateFromServer)
                // MAX_PUSH_ID is client→server only; a server sending one is a violation (RFC 9114 §7.2.7).
                is Http3Frame.MaxPushId ->
                    throw Http3StreamException(Http3Violation.MaxPushIdFromServer)
                // GREASE/unknown frames are ignored (RFC 9114 §9); a reserved HTTP/2 type is FRAME_UNEXPECTED.
                is Http3Frame.Unknown -> frame.rejectIfReservedHttp2Frame()
                // PUSH_PROMISE is a request-stream frame and never valid on the control stream (§7.2.5).
                is Http3Frame.PushPromise ->
                    throw Http3StreamException(Http3Violation.PushPromiseOnControlStream)
                // SETTINGS may appear only once, as the first frame; a second is a violation (§7.2.4).
                is Http3Frame.Settings ->
                    throw Http3StreamException(Http3Violation.SecondSettingsFrame)
                // DATA/HEADERS are request-stream frames and are never valid on the control stream (§4.1).
                is Http3Frame.Data, is Http3Frame.Headers ->
                    throw Http3StreamException(
                        Http3Violation.UnexpectedFrame(frame.wireType, Http3FrameContext.CONTROL_STREAM),
                    )
            }
        }
    }

    /**
     * Record a fatal connection-level protocol violation (RFC 9114 §8) and close the connection.
     * Completes [connectionError] / [awaitConnectionError], unblocks any [peerSettings] awaiter with
     * the cause, and sends a CONNECTION_CLOSE carrying [Http3StreamException.errorCode] as the
     * application error code ([QuicLink.closeWithError]). Idempotent — only the first error is kept;
     * a close that fails because the connection is already gone is ignored (the error is recorded
     * regardless).
     */
    private suspend fun abortConnection(error: Http3StreamException) {
        if (!connectionErrorDeferred.complete(error)) return
        connectionErrorOrNull = error
        link.watch.tell { ConnectionAborted(it, H3Role.Client, error.violation) }
        if (!peerSettingsDeferred.isCompleted) peerSettingsDeferred.completeExceptionally(error)
        try {
            link.closeWithError(error.errorCode)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (!alreadyGone(e)) throw e
            // Connection already torn down — the protocol error is still recorded and surfaced to callers.
        }
    }

    /**
     * Read and discard a peer unidirectional stream this client does not interpret — a reserved/GREASE
     * type (RFC 9114 §6.2/§9), a WebTransport stream with WebTransport disabled — until the peer ends or
     * resets it, so its flow-control window stays open.
     *
     * **No deadline**, the mirror of [Http3ServerConnection.drain] and for the same reason: a stream
     * that reaches here is idle by design, and the connection's idle timeout is its liveness. The
     * deadline is passed explicitly because a QUIC stream carries the transport's `Deadline.Within`,
     * under which an ordinary quiet GREASE stream would expire at 15s and [route]'s stalled-stream arm
     * would report it as a stall.
     *
     * No **critical** stream reaches here on this role, which is why — unlike
     * [Http3ServerConnection.drainCriticalStream] — there is nothing to escalate on end-of-stream:
     * [route] gives each of the three a reader unconditionally. The server's drain is the one that has to
     * care, because a static-only server has no pump for the QPACK streams to hand them to.
     */
    private suspend fun drain(stream: H3Stream) = stream.discardToEnd(Duration.INFINITE)

    // --- Server push handlers (RFC 9114 §4.6) ---

    /**
     * Validate a Push ID against the limit this client advertised (RFC 9114 §7.2.5 / §4.6). When push
     * was never enabled (no MAX_PUSH_ID sent), or the id exceeds the maximum, this is a connection
     * error of type H3_ID_ERROR: abort the connection (sending CONNECTION_CLOSE with the code) and
     * throw so the local read unwinds. Aborting here means the violation is signalled regardless of
     * which path — request stream or push stream — detected it.
     */
    private suspend fun validatePushId(pushId: Long) {
        if (maxPushId >= 0 && pushId in 0..currentMaxPushId) return
        val error =
            Http3StreamException(
                if (maxPushId < 0) {
                    Http3Violation.PushDisabled
                } else {
                    Http3Violation.PushIdExceedsMax(pushId, currentMaxPushId)
                },
            )
        abortConnection(error)
        throw error
    }

    /**
     * Keep a rolling push window open (RFC 9114 §7.2.7): once an observed push id consumes more than
     * half the credit above the current maximum, re-issue MAX_PUSH_ID to `observed + window` (window =
     * the initially advertised maxPushId + 1). MAX_PUSH_ID only ever increases, as the RFC requires.
     * No-op when push is disabled. Call after [validatePushId], outside any pushMutex section.
     */
    private suspend fun maybeExtendMaxPushId(observedPushId: Long) {
        if (maxPushId < 0) return
        val window = maxPushId + 1
        val newMax =
            pushMutex.withLock {
                if (currentMaxPushId - observedPushId > window / 2) return // ample headroom remains
                val target = observedPushId + window
                if (target <= currentMaxPushId) return
                currentMaxPushId = target
                target
            }
        writeControlFrame(Http3Frame.MaxPushId(newMax))
    }

    /**
     * Handle a PUSH_PROMISE (RFC 9114 §7.2.5) received on a request stream [requestStreamId]: validate
     * the push id, decode the promised request (QPACK, against the request stream's context), and — the
     * first time this id is promised — emit an [Http3ServerPush] on [pushes]. Duplicate promises for the
     * same id (permitted by §4.6) are ignored after the first.
     */
    private suspend fun onPushPromiseFrame(
        frame: Http3Frame.PushPromise,
        requestStreamId: Http3StreamId,
        reader: Http3StreamReader,
    ) {
        validatePushId(frame.pushId)
        maybeExtendMaxPushId(frame.pushId)
        val promised = decodePromisedRequest(frame.encodedFieldSection, requestStreamId, reader)
        pushMutex.withLock {
            val entry = pushEntries.getOrPut(frame.pushId) { PushEntry() }
            if (entry.promised) return // already emitted for this id
            entry.promised = true
            entry.promisedMethod = promised.method.token
            val push = Http3ServerPush(frame.pushId, promised, { takePush(entry) }, ::cancelPush)
            pushChannel.trySend(push) // UNLIMITED — only fails once the channel is closed at teardown
        }
    }

    /** Decode a PUSH_PROMISE field section into the promised request's pseudo-headers + headers. */
    private suspend fun decodePromisedRequest(
        section: ReadBuffer,
        streamId: Http3StreamId,
        reader: Http3StreamReader,
    ): Http3PromisedRequest {
        // Nobody closes a promise: its fields live on the heap, not in the connection's factory.
        val received = decoder.decodeSection(section, streamId, pool, BufferFactory.managed(), reader)
        Http3MessageRules.request(received)

        fun pseudo(name: String): String =
            received.pseudoValue(
                name,
                { it },
                { throw Http3StreamException(Http3Violation.MissingPseudoHeader(name, inPushPromise = true)) },
            )
        return Http3PromisedRequest(
            method = typed(":method") { Method(pseudo(":method")) },
            scheme = typed(":scheme") { Scheme(pseudo(":scheme")) },
            authority = typed(":authority") { Authority(pseudo(":authority")) },
            path = typed(":path") { RequestTarget(pseudo(":path")) },
            headers = received.fields,
        )
    }

    /**
     * Read a server-initiated push stream (RFC 9114 §4.6). The 0x01 type prefix was consumed by the
     * router; the stream header's remaining field is the Push ID. After validating it and reading the
     * pushed response's HEADERS, complete the matching push's response, then park until that response
     * is closed — keeping the stream open so its body streams lazily. This coroutine (not the router)
     * owns releasing the [frames] reader and closing the [stream]; the reader passes to the [Http3Response]
     * once it is built (it releases the reader on close), so we only release it ourselves on an early failure.
     */
    private suspend fun handlePushStream(
        stream: H3Stream,
        frames: Http3StreamReader,
    ) {
        var entry: PushEntry? = null
        var responseOwnsReader = false
        var streamOwner = PushStreamOwner.Handler
        try {
            val pushId = frames.nextVarInt(config.readPolicy.toDuration())
            validatePushId(pushId)
            maybeExtendMaxPushId(pushId)
            entry = pushMutex.withLock { pushEntries.getOrPut(pushId) { PushEntry() }.also { it.pushStream = stream } }
            if (entry.cancelled) {
                stream.resetQuietly(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled)
                return
            }
            // A push stream carries a response message but never a PUSH_PROMISE (onPushPromise = null).
            val response =
                readResponseHead(stream, frames, onPushPromise = null) { fields, status ->
                    Http3MessageRules.pushedResponse(fields, status) { entry.promisedMethod }
                }
            responseOwnsReader = true
            entry.responseDeferred.complete(response)
            when (awaitClosedOrEnded(response)) {
                PushPark.Closed -> Unit
                // A response the application took: the bytes the connection still holds are its to read, and its close
                // is the application's. One it never took gives its buffers back now; nobody can take it any more.
                PushPark.ConnectionEnded ->
                    if (entry.taking.compareAndSet(UNTAKEN, ABANDONED)) response.close() else streamOwner = PushStreamOwner.Response
            }
        } catch (e: Http3TransportException) {
            // The Push ID, or the response HEADERS after it, never came: name the stall, tell the peer (RFC 9114
            // §4.6), and fail the push that was waiting on it. Once the Push ID has arrived there is one; before
            // that there is nothing to fail, and the reset is the only report the stall can get. Any other
            // transport failure fails the waiting push as the stream's error.
            val failure =
                when (e.failure) {
                    is Http3TransportFailure.NotNow.ReadDeadlinePassed -> abandonStalledStream(stream, config.readPolicy.toDuration(), e)
                    is Http3TransportFailure.Gone.ConnectionEnded,
                    is Http3TransportFailure.Gone.PeerStopped,
                    is Http3TransportFailure.Gone.WriteDeadlinePassed,
                    Http3TransportFailure.NotNow.OpenDeadlinePassed,
                    is Http3TransportFailure.Gone.ReadingStopped,
                    is Http3TransportFailure.ReadRefused,
                    is Http3TransportFailure.NotNow.SenderBusy,
                    is Http3TransportFailure.NeverThis.TooLarge,
                    -> Http3StreamException(Http3Violation.PushStreamError(e))
                }
            entry?.let { if (!it.responseDeferred.isCompleted) it.responseDeferred.completeExceptionally(failure) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (!isMalformedInput(e) && !alreadyGone(e)) {
                // Our own bug, not the peer's push stream: the waiting push gets the bug itself, and the stream's
                // handler throws it (QUIC resets the stream and reports it).
                entry?.let { if (!it.responseDeferred.isCompleted) it.responseDeferred.completeExceptionally(e) }
                throw e
            }
            val ex =
                when (e) {
                    is Http3StreamException -> e
                    else -> Http3StreamException(Http3Violation.PushStreamError(e))
                }
            // Past its Push ID a push stream's violation is answered as a request stream's (§4.1, §7.1); a stream that
            // ended inside its header is tolerated (§6.2).
            entry?.let {
                if (!it.responseDeferred.isCompleted) it.responseDeferred.completeExceptionally(ex)
                if (e is Http3StreamException) reactToResponseError(stream, e)
            }
        } finally {
            if (!responseOwnsReader) frames.release()
            when (streamOwner) {
                PushStreamOwner.Handler -> stream.close()
                PushStreamOwner.Response -> Unit
            }
        }
    }

    /** The pushed response of [entry], marked taken; one whose buffers went back at the connection's end is its end. */
    private suspend fun takePush(entry: PushEntry): Http3Response {
        val response = entry.responseDeferred.await()
        entry.taking.compareAndSet(UNTAKEN, TAKEN)
        return when (entry.taking.load()) {
            ABANDONED -> throw Http3TransportException(Http3TransportFailure.Gone.ConnectionEnded(link.awaitEnd()))
            else -> response
        }
    }

    /** What woke a push stream's parked handler. */
    private enum class PushPark { Closed, ConnectionEnded }

    /** Who closes a push stream: its handler, or, once the connection ended under an unread response, nobody else. */
    private enum class PushStreamOwner { Handler, Response }

    /**
     * Parks a push stream's handler until the application closes the pushed [response], or the connection ends: a
     * handler that outlived the connection would keep [QuicLink.handleStreams] from ever returning.
     */
    private suspend fun awaitClosedOrEnded(response: Http3Response): PushPark =
        coroutineScope {
            val closed = async { response.awaitClosed() }
            val ended = async { link.awaitEnd() }
            select {
                closed.onAwait { PushPark.Closed }
                ended.onAwait { PushPark.ConnectionEnded }
            }.also { coroutineContext.cancelChildren() }
        }

    /**
     * Decline a server push (RFC 9114 §7.2.3), driven by [Http3ServerPush.cancel]: mark it cancelled,
     * send CANCEL_PUSH on the control stream, reset the push stream if it has arrived, and fail an
     * awaiting [Http3ServerPush.response]. Works whether the push stream has arrived yet or not.
     */
    private suspend fun cancelPush(pushId: Long) {
        val entry =
            pushMutex.withLock {
                pushEntries.getOrPut(pushId) { PushEntry() }.also { it.cancelled = true }
            }
        try {
            writeControlFrame(Http3Frame.CancelPush(pushId))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (!alreadyGone(e)) throw e
            // Connection already gone — the local cancellation below still applies.
        }
        entry.pushStream?.resetQuietly(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled)
        if (!entry.responseDeferred.isCompleted) {
            entry.responseDeferred.completeExceptionally(
                Http3StreamException(Http3Violation.PushCancelledByClient(pushId)),
            )
        }
    }

    /** A server CANCEL_PUSH (RFC 9114 §7.2.3): the server withdrew a promise. Fail any waiter. */
    private suspend fun onServerCancelPush(pushId: Long) {
        val entry = pushMutex.withLock { pushEntries[pushId] } ?: return
        entry.cancelled = true
        if (!entry.responseDeferred.isCompleted) {
            entry.responseDeferred.completeExceptionally(
                Http3StreamException(Http3Violation.PushCancelledByServer(pushId)),
            )
        }
        entry.pushStream?.resetQuietly(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled)
    }

    companion object {
        /** `:method`, `:scheme`, `:authority` and `:path`: the fields every request head starts with. */
        private const val PSEUDO_FIELDS = 4

        /** [PushEntry.taking]: nobody has taken the pushed response yet. */
        private const val UNTAKEN = 0

        /** [PushEntry.taking]: the application took it, and closes it. */
        private const val TAKEN = 1

        /** [PushEntry.taking]: the connection ended first, and its buffers went back. */
        private const val ABANDONED = 2

        /** The QPACK dynamic-table capacity we advertise (and cap our encoder at), in octets. */
        private const val QPACK_MAX_TABLE_CAPACITY: Long = 4096

        /** The number of blocked streams we permit the peer's encoder to create (RFC 9204 §5). */
        private const val QPACK_BLOCKED_STREAMS: Long = 100

        /**
         * Bootstraps HTTP/3 over [link]: opens the client control + QPACK encoder/decoder unidirectional
         * streams, sends the type prefixes and SETTINGS, and starts handling the peer's streams in [scope].
         * Returns once those are sent; [peerSettings] then resolves when the peer's control stream arrives.
         *
         * Server push (RFC 9114 §4.6) is opt-in via [maxPushId]: the default -1 disables it (no
         * MAX_PUSH_ID is sent, so the server may not push and any push is an H3_ID_ERROR). A value
         * >= 0 sends MAX_PUSH_ID and lets the server push ids `0..maxPushId`; consume the pushes via
         * [pushes].
         */
        internal suspend fun bootstrap(
            scope: CoroutineScope,
            link: QuicLink,
            options: TransportConfig,
            maxPushId: Long,
            webTransport: WebTransportRouting = WebTransportRouting.Off,
        ): Http3Connection {
            val control = link.openUniStream()
            val qpackEncoder = link.openUniStream()
            val qpackDecoder = link.openUniStream()
            return Http3Connection(scope, link, options, control, qpackEncoder, qpackDecoder, maxPushId, webTransport)
                .also {
                    it.start()
                    link.connection.layerAbove(it.layer)
                }
        }
    }
}
