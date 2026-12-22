package com.ditchoom.http.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.ContentTooLarge
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNames
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Later
import com.ditchoom.http.NotProcessed
import com.ditchoom.http.Refused
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.RetryHint
import com.ditchoom.http.Status
import com.ditchoom.http.StatusClass
import com.ditchoom.http.Undecodable
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.api.HttpResultOr
import com.ditchoom.http.api.WithHead
import com.ditchoom.http.valueBytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.keptMemory
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.EvidenceBudget
import com.ditchoom.outcome.EvidenceLimits
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.Unavailable
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.asEnd
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallId
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Repeat
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.sansio.call.Resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

/**
 * One call of a generated method, staged: the request target and fields ([path], [segment], [query], [header]), the
 * content ([body]), then [receive] (the content decoded whole) or [receiveEach] (the content streamed to a handler),
 * which run the call through the client's interceptors and answer. Pooled by its [Http] and valid from [Http.begin]
 * until that call returns; generated code is its only caller.
 *
 * It is also the call's [CallInfo] and terminal [Attempt]: one object per call in flight, reused, so a call allocates
 * only what its values need (the target text, the head, the decoded value). A connection never reaches it: the lane
 * answers one attempt's reception, and a late answer reaches no other attempt.
 */
@ExperimentalHttpApi
@HttpBindingApi
public class Exchange internal constructor(
    private val http: Http,
) : CallInfo,
    Attempt<Any> {
    private val pool = http.core.pool
    private val settings = http.core.settings
    private val maxContent = settings.maxContentBytes.inWholeBytes
    private val authority = http.core.authority.text
    private val claimed = AtomicInt(0)
    private val bound = http.interceptors.wrap(this, this)

    // ── the request, built by the caller ─────────────────────────────────────────────────────────────────────────
    private var route: Route = NoRoute
    private val target = StringBuilder(64)
    private var queries = 0
    private val buffers = http.core.buffers
    private val fields = FieldList(buffers)
    private val digits = StringBuilder(20)
    private var head: RequestHead = NoHead
    private var content: ReadBuffer = ReadBuffer.EMPTY_BUFFER
    private var contentFrom = 0
    private var contentTo = 0
    private var hasContent = 0
    private var decoder: BodyDecoder<Any> = Bodies.Discard

    /** Whether a success keeps its head's fields too: [readHeaded] asks. */
    private var headWanted: HeadWanted = HeadWanted.OnFailure

    /** The handler of a streamed call ([receiveEach]), or [NoHandler] for a decoded one; [OnLane] for one on the lane. */
    private var handler: FlowCollector<ReadBuffer> = NoHandler

    /** The handler of a call streamed on the connection's thread ([PieceDelivery.ConnectionThread]). */
    private var onLane: PieceHandler = NoPieceHandler

    override var id: CallId = CallId(0)
        private set
    override var replay: ReplaySafety = ReplaySafety.Unsafe
        private set
    override val resume: Resume get() = Resume.FromStart

    // ── the attempts, on the caller ──────────────────────────────────────────────────────────────────────────────

    /** The connection lent to this call, or [Slot.Vacant] between calls. */
    internal var conn: Slot = Slot.Vacant
    internal var lease = 0L
    private var idleNanos = Pool.FRESH

    /** 0 on a call's first try, 1 on its one retry on a fresh connection: a field, not a frame's local. */
    private var tries = 0

    /** How far [receive] is without a frame of its own: [S_WHOLE], [S_TRIED] or [S_RETRY]. */
    private var stage = S_WHOLE
    private var result: CallResult<Any> = NO_RESULT

    /** The attempt under way, or the last one: what the connection's lane writes and the caller reads once resumed. */
    private var reception = Reception(pool, buffers, maxContent)

    /** 1 once the caller left an attempt (a throw, a cancel): its lane may still read the request, so this is not pooled again. */
    private var abandoned = 0

    /** Whether the current call put an attempt on a connection: before that, [reception] still holds an earlier call's end. */
    private var placedAttempt = false

    /** The statuses the call's own error type declares, with how each is read; empty for a call with none. */
    @PublishedApi internal var declaredStatuses: Map<Int, DeclaredStatus<Any>> = emptyMap()

    /** What the last answered attempt's declared status read from its content, or [NoDeclared]. */
    @PublishedApi internal var declaredValue: Any = NoDeclared

    /** The status an interceptor named when it answered without the network ([answered]); 0 when none did. */
    @PublishedApi internal var answeredStatus: Int = 0

    /** The cap of the copy an `Unreadable` and the content of a failure keep, or [NO_CAP] when the call is not read as a result. */
    @PublishedApi internal var resultCap: Int = NO_CAP

    /** 1 while an interceptor runs the attempt. */
    private val running = AtomicInt(0)

    internal fun claim(): Boolean = claimed.compareAndSet(0, 1)

    internal fun begin(
        route: Route,
        id: Long,
    ) {
        this.route = route
        this.id = CallId(id)
        replay = route.replay
        placedAttempt = false
        resultCap = NO_CAP
        answeredStatus = 0
        declaredStatuses = emptyMap()
        declaredValue = NoDeclared
        target.setLength(0)
        queries = 0
        fields.clear()
        fields.add(FieldNames.Host, authority)
        for (i in route.names.indices) fields.add(route.names[i], route.values[i])
        content = ReadBuffer.EMPTY_BUFFER
        hasContent = 0
    }

    /** Appends [literal] to the target as it is: a path or query part checked when the API was processed. */
    public fun path(literal: String) {
        target.append(literal)
        if (queries == 0 && literal.indexOf('?') >= 0) queries = 1
    }

    /** Appends [value] as one percent-encoded path segment. */
    public fun segment(value: CharSequence): Unit = percentEncode(value, target, ::keptInSegment)

    /** Appends [value] as a path segment: its decimal digits. */
    public fun segment(value: Long) {
        target.append(value)
    }

    /** Appends [value], already percent-encoded, to the path; `/` stays a separator. */
    public fun rawPath(value: CharSequence): Unit = percentEncode(value, target, ::keptInRawPath)

    /** Adds the query parameter [name]=[value], both percent-encoded. */
    public fun query(
        name: String,
        value: CharSequence,
    ) {
        querySeparator()
        percentEncode(name, target, ::keptInQuery)
        target.append('=')
        percentEncode(value, target, ::keptInQuery)
    }

    /** Adds the query parameter [name]=[value] in decimal. */
    public fun query(
        name: String,
        value: Long,
    ) {
        querySeparator()
        percentEncode(name, target, ::keptInQuery)
        target.append('=')
        target.append(value)
    }

    private fun querySeparator() {
        target.append(if (queries == 0) '?' else '&')
        queries++
    }

    /**
     * Adds the field [name]: [value]. `Idempotency-Key` makes the call replay-safe.
     *
     * @throws com.ditchoom.http.InvalidSyntax when [value] is not a field value.
     * @throws FieldReserved when [name] is one the connection writes itself.
     */
    public fun header(
        name: FieldName,
        value: CharSequence,
    ) {
        checkNotReserved(name)
        fields.add(name, value)
        if (isIdempotencyKey(name)) replay = ReplaySafety.Safe
    }

    /** Adds the field [name] with [value] in decimal. */
    public fun header(
        name: FieldName,
        value: Long,
    ) {
        digits.setLength(0)
        digits.append(value)
        header(name, digits)
    }

    /** The request's content: [value] written by [encoder], now (off a main thread), and kept for a retry. */
    public suspend fun <B> body(
        encoder: BodyEncoder<B>,
        value: B,
    ) {
        val bytes = offMain { encoder.encode(value, buffers) }
        content = bytes
        contentFrom = bytes.position()
        contentTo = bytes.limit()
        hasContent = 1
        fields.add(FieldNames.ContentType, encoder.contentType)
        digits.setLength(0)
        digits.append(bytes.remaining())
        fields.add(FieldNames.ContentLength, digits)
    }

    /**
     * Runs the call through the client's interceptors and answers: the content decoded by [decoder] for a 2xx, else
     * why not. A response with no length is whole when the server closes (see [Http]). The exchange goes back to its pool
     * when this returns, and is dropped when the caller is cancelled.
     */
    @Suppress("UNCHECKED_CAST")
    public suspend inline fun <T : Any> read(decoder: BodyDecoder<T>): Outcome<T> {
        // Inlined: a suspend function that answers an Outcome is never a tail call on the JVM, so the generated method
        // has a frame, and the wait for the response is in that one.
        if (start(decoder)) suspendCancellableCoroutine { submit(it) }
        if (!settle(currentCoroutineContext())) finish()
        return take() as Outcome<T>
    }

    /**
     * As [read], and the answer's head: its fields in managed memory for every answer (a failure's always are kept; a success's are
     * kept because this asks). The redirect hop's call.
     */
    internal suspend fun readHeaded(decoder: BodyDecoder<*>): Headed {
        headWanted = HeadWanted.Always
        if (start(decoder)) suspendCancellableCoroutine { submit(it) }
        if (!settle(currentCoroutineContext())) finish()
        val kept = reception.keptHead()
        val status = reception.status
        return Headed(take(), status, kept)
    }

    /**
     * [read], answered as an [HttpResult]: the exact status of a success, every other status as its case with the response's head
     * and the start of its content, content that does not decode as `Unreadable` (a copy of up to [unreadableCapBytes] bytes), a
     * request that never left as `NotSent` and one that left without a usable response as `NoResponse`. Never throws for the
     * network; a cancelled caller still gets its `CancellationException`.
     */
    public suspend inline fun <T : Any> readResult(
        decoder: BodyDecoder<T>,
        unreadableCapBytes: Int = HttpResult.Unreadable.DEFAULT_CAP_BYTES,
    ): HttpResult<T> {
        resultCap = unreadableCapBytes
        if (start(decoder)) suspendCancellableCoroutine { submit(it) }
        if (!settle(currentCoroutineContext())) finish()
        return resulted(false, emptyMap()) as HttpResult<T>
    }

    /**
     * [readResult] for a call with its own error type: a status [declared] names (code to [DeclaredStatus]) comes back as
     * [HttpResultOr.Refused], its content read when the case has a decoder; content that does not decode is `Unreadable`.
     */
    public suspend inline fun <T : Any, E : Any> readResultOr(
        decoder: BodyDecoder<T>,
        declared: Map<Int, DeclaredStatus<E>>,
        unreadableCapBytes: Int = HttpResult.Unreadable.DEFAULT_CAP_BYTES,
    ): HttpResultOr<T, E> {
        resultCap = unreadableCapBytes
        declaredStatuses = declared
        if (start(decoder)) suspendCancellableCoroutine { submit(it) }
        if (!settle(currentCoroutineContext())) finish()
        return resulted(false, declared) as HttpResultOr<T, E>
    }

    /** [readResult] whose success also holds the response's head. */
    public suspend inline fun <T : Any> readResultWithHead(
        decoder: BodyDecoder<T>,
        unreadableCapBytes: Int = HttpResult.Unreadable.DEFAULT_CAP_BYTES,
    ): HttpResult<WithHead<T>> {
        asksHead()
        resultCap = unreadableCapBytes
        if (start(decoder)) suspendCancellableCoroutine { submit(it) }
        if (!settle(currentCoroutineContext())) finish()
        return resulted(true, emptyMap()) as HttpResult<WithHead<T>>
    }

    /** [readResultOr] whose success also holds the response's head. */
    public suspend inline fun <T : Any, E : Any> readResultOrWithHead(
        decoder: BodyDecoder<T>,
        declared: Map<Int, DeclaredStatus<E>>,
        unreadableCapBytes: Int = HttpResult.Unreadable.DEFAULT_CAP_BYTES,
    ): HttpResultOr<WithHead<T>, E> {
        asksHead()
        resultCap = unreadableCapBytes
        declaredStatuses = declared
        if (start(decoder)) suspendCancellableCoroutine { submit(it) }
        if (!settle(currentCoroutineContext())) finish()
        return resulted(true, declared) as HttpResultOr<WithHead<T>, E>
    }

    /** What the finished call came to, as the result; takes the call's outcome. */
    @PublishedApi
    internal fun resulted(
        withHead: Boolean,
        declared: Map<Int, DeclaredStatus<Any>>,
    ): Any {
        val received = placedAttempt && reception.outcome == Reception.O_ANSWERED
        // What an interceptor named for its own answer wins over the status of an attempt it did not use.
        val status =
            when {
                answeredStatus != 0 -> answeredStatus
                received -> reception.status
                else -> 0
            }
        val sent = placedAttempt && (reception.outcome == Reception.O_ENDED || reception.outcome == Reception.O_ANSWERED)
        resultCap = NO_CAP
        // A plain success is its Success object and nothing more: no head is made for it.
        if (status in 200..299 && !withHead && result is CallResult.Ok<*>) return plainSuccessOf(take(), status)
        if (status == 0) return unansweredResultOf(take(), sent)
        // The head is read from the attempt, which take() gives back to its pool.
        val head = answeredHead(status, answeredStatus == 0)
        val read = declaredValue
        return httpResultOf(take(), head, withHead, declared, read)
    }

    /**
     * The response head of the attempt that was answered with [status]: the one place the result mapping takes a head from the
     * client. The lane kept the response's fields for a failure and for a call that asked ([asksHead]), in garbage-collected memory
     * ([keptMemory]) because the application may keep the result for as long as it likes and nobody frees it; that head is the result's.
     * Where the answer is an interceptor's own, or the lane kept none, the head holds the status and the retry hint only.
     */
    @OptIn(InternalIoApi::class)
    private fun answeredHead(
        status: Int,
        received: Boolean,
    ): ResponseHead {
        val kept = if (received) reception.keptHead() else HeadKept.None
        if (kept is HeadKept.Of) return ResponseHead(Status(status), HttpVersion.Http11, kept.fields)
        val fields: Fields =
            when (val hint = if (received) reception.hint else RetryHint.Unstated) {
                is RetryHint.After ->
                    FieldList(
                        keptMemory(),
                    ).also { it.add(FieldNames.RetryAfter, hint.delay.inWholeSeconds.toString()) }
                RetryHint.Unstated -> Fields.Empty
            }
        return ResponseHead(Status(status), HttpVersion.Http11, fields)
    }

    /** The next answer keeps its head's fields even when it succeeds: the call's result holds its head. */
    @PublishedApi
    internal fun asksHead() {
        headWanted = HeadWanted.Always
    }

    /** The first attempt sent without waiting: false when there is nothing to wait for yet. */
    @PublishedApi
    internal fun start(decoder: BodyDecoder<*>): Boolean {
        prepare(decoder)
        tries = 0
        stage = S_WHOLE
        if (bound !== this || pool.tryAcquire(this, false) != Pool.GOT) return false
        stage = S_TRIED
        return place()
    }

    /** The first attempt's answer, when it is this call's and [context] may decode it; false leaves it to [finish]. */
    @PublishedApi
    internal fun settle(context: CoroutineContext): Boolean {
        if (stage == S_WHOLE) return false
        if (retryFresh()) {
            stage = S_RETRY
            return false
        }
        if (isMain(context)) return false
        result = answer()
        return true
    }

    /** What [start] and [settle] left: the interceptors or a wait for a permit, the retry, or a decode off the main thread. */
    @PublishedApi
    internal suspend fun finish() {
        result =
            when (stage) {
                S_TRIED -> answerOffMain()
                S_RETRY -> attempts()
                else -> if (bound === this) attempts() else bound.run()
            }
    }

    /** The call's answer; the exchange goes back to its pool. */
    @PublishedApi
    internal fun take(): Outcome<Any> {
        val answered = result
        result = NO_RESULT
        recycle()
        return answered.outcome()
    }

    /**
     * Runs the call through the client's interceptors and, for a 2xx, hands its content to [each] piece by piece as it
     * arrives, without a copy: a piece is valid only inside [each] and is released when [each] returns or throws, so a
     * slow [each] is the backpressure (the connection holds no more than its bound; on HTTP/2 the stream's window).
     * Answers `Ok` once the content was read whole, or the [End] that cut it; content with no length is whole when the
     * server closes (see [Http]). What [each] throws is rethrown unchanged, as from `Flow.collect`, every piece released
     * and the connection ended when content was left unread. Any other status is a failure with its body, as for [receive].
     *
     * [each] runs on the caller's dispatcher, or off the main thread (see [HttpSettings.dispatcher]) when the caller is on
     * one. Once a piece may have reached [each], the call is no longer replay-safe: an interceptor does not send it again.
     */
    @Suppress("UNCHECKED_CAST")
    public suspend fun readEach(each: FlowCollector<ReadBuffer>): Outcome<Unit> {
        handler = each
        prepare(Bodies.Discard)
        val result = streamedAttempts()
        recycle()
        return result.outcome() as Outcome<Unit>
    }

    /**
     * As `receiveEach(each)`, with the pieces delivered where [delivery] says: [PieceDelivery.CallerDispatcher] is
     * `receiveEach(each)` itself; [PieceDelivery.ConnectionThread] runs its handler on the connection's thread as each
     * piece is read, and resumes this call once, when the content ends (see its rules: it must not block).
     */
    @Suppress("UNCHECKED_CAST")
    public suspend fun readEach(delivery: PieceDelivery): Outcome<Unit> =
        when (delivery) {
            is PieceDelivery.CallerDispatcher -> readEach(delivery.each)
            is PieceDelivery.ConnectionThread -> {
                handler = OnLane
                onLane = delivery.each
                prepare(Bodies.Discard)
                val result = streamedAttempts()
                recycle()
                result.outcome() as Outcome<Unit>
            }
        }

    /** The attempts of a streamed call: when its handler threw, the exchange is pooled again before the throw goes on. */
    @Suppress("NOTHING_TO_INLINE")
    private suspend inline fun streamedAttempts(): CallResult<Any> =
        try {
            tries = 0
            if (bound === this) attempts() else bound.run()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Not when it left content unread: the lane may still call it ([recycle] keeps it out of the pool then).
            recycle()
            throw e
        }

    private fun prepare(decoder: BodyDecoder<*>) {
        this.decoder = decoder
        for (step in http.steps) step.apply(fields, this)
        // The previous call's head again when it asked for the same: a client polling one resource builds no head.
        val last = head
        val text: CharSequence = if (target.isEmpty()) "/" else target
        if (last.fields !== fields || last.method != route.method || !last.target.text.contentEquals(text)) {
            head = RequestHead(route.method, RequestTarget(text.toString()), HttpVersion.Http11, fields)
        }
        reception.carry(head, content, hasContent, headWanted)
    }

    // ── Attempt ──────────────────────────────────────────────────────────────────────────────────────────────────

    /** Sent again whatever the method when the server did not act on it; when replay-safe if it may have, or never heard. */
    override fun repeat(why: Failure): Repeat =
        when (why) {
            is NotProcessed -> Repeat.Always
            is Unavailable -> Repeat.WhenSafe
            is End.ByUs -> Repeat.Never
            is End.ByPeer, is End.Broke -> Repeat.WhenSafe
            is Rejected -> Repeat.Never
        }

    /**
     * One try through the interceptors: once more on a fresh connection when a reused one failed in a way that allows it.
     *
     * @throws AttemptRunning when a run of this call is still under way: one call answers one response at a time.
     */
    override suspend fun run(): CallResult<Any> {
        if (!running.compareAndSet(0, 1)) throw AttemptRunning()
        try {
            tries = 0
            return attempts()
        } finally {
            running.store(0)
        }
    }

    /**
     * The attempts, inlined into the one frame that runs them ([finish]'s or [receiveEach]'s, or [run]'s under interceptors): taking a
     * connection and answering suspend only when they must wait (a permit, a decode moved off a main thread), so a call
     * on an idle pooled connection suspends once, for its response.
     */
    @Suppress("NOTHING_TO_INLINE")
    private suspend inline fun attempts(): CallResult<Any> {
        // Only `this` is live across the suspension for the response, so the frame holding it stays small.
        while (true) {
            var got = pool.tryAcquire(this, tries != 0)
            if (got == Pool.WAIT) got = pool.acquire(this, tries != 0)
            if (got != Pool.GOT) return refused(got)
            if (place()) {
                try {
                    suspendCancellableCoroutine(::submit)
                } catch (e: CancellationException) {
                    leave()
                    throw e
                }
            }
            if (reception.streaming == Reception.ON_LANE) return handledOnLane()
            // A streamed 2xx resumes at its head: the lane still writes the attempt's state, so only the stream is read.
            if (reception.streaming == Reception.ON_CALLER) {
                return if (onMain()) withContext(workOf(settings.dispatcher)) { streamed() } else streamed()
            }
            if (retryFresh()) continue
            return if (onMain()) answerOffMain() else answer()
        }
    }

    private fun refused(got: Int): CallResult<Any> = CallResult.failed(if (got == Pool.BUSY) BUSY else pool.refusal())

    /** Whether to try once more, on a fresh connection: the first try's reused connection failed in a way that allows it. */
    private fun retryFresh(): Boolean {
        if (tries != 0 || idleNanos == Pool.FRESH || !staleRetryAllowed()) return false
        reception.releaseContent()
        tries = 1
        return true
    }

    /**
     * A reused connection failed before any response byte: the server closed it as the request went out. Sent again on
     * a fresh connection when provably nothing was sent, or when the call is replay-safe; never otherwise.
     */
    private fun staleRetryAllowed(): Boolean {
        val r = reception
        if (r.outcome == Reception.O_NOT_PROCESSED) return true
        return r.outcome == Reception.O_ENDED && r.status == 0 && r.received == 0L && replay == ReplaySafety.Safe
    }

    /** Begins the attempt and takes the lent connection's one place: false, the attempt not processed, when it could not. */
    private fun place(): Boolean {
        val c = conn
        if (c !is Conn) return false
        if (!reception.isReusable) reception = freshReception()
        placedAttempt = true
        val turn = reception.begin(id.raw, c, lease, handler, onLane)
        if (c.line.place(reception, turn, lease)) return true
        reception.notPlaced()
        pool.retire(c, lease).let { }
        return false
    }

    /** A reception for an attempt after one the caller left, whose lane may still read that one's request content: a copy. */
    private fun freshReception(): Reception {
        val fresh = Reception(pool, buffers, maxContent)
        if (hasContent == 0) {
            fresh.carry(head, ReadBuffer.EMPTY_BUFFER, 0, headWanted)
        } else {
            val copy = buffers.allocate((contentTo - contentFrom).bytes)
            copy.write(content, contentFrom, contentTo - contentFrom)
            copy.resetForRead()
            fresh.carry(head, copy, hasContent)
        }
        return fresh
    }

    /** Waits for the place [place] took: on the lane, the response's end, or the session's, resumes [cont]. */
    @PublishedApi
    internal fun submit(cont: CancellableContinuation<Unit>) {
        pool.pause(Pool.BEFORE_SUBMIT)
        reception.submit(cont)
    }

    /** The caller left the attempt: the connection is ended, what was held is released, and this is not pooled again. */
    private fun leave() {
        val r = reception
        r.leave()
        if (handler !== NoHandler && handler !== OnLane) r.stream.close()
        // The handler on the lane may have had a piece.
        if (handler === OnLane && r.mayHaveHandled) replay = ReplaySafety.Unsafe
        abandoned = 1
    }

    // ── the caller, after the attempt ─────────────────────────────────────────────────────────────────────────────

    /** A request nothing of which was sent: what the dial said when no link was made, else that it was not acted on. */
    private fun notProcessed(): Failure {
        if (pool.isClosed) return CLOSED
        return when (val e = reception.end) {
            is End -> NOT_PROCESSED
            is Unavailable, is Rejected -> e
        }
    }

    /** A request cut by [end]: that end. One this side ended to retire the connection is no choice of the caller's: lost. */
    private fun interrupted(end: Failure): End {
        if (pool.isClosed) return CLOSED
        val e = end.asEnd()
        return if (e is End.ByUs) LOST else e
    }

    /** What [content] from [from] to its limit holds, as far as the client's evidence limits keep it. */
    private fun evidence(
        content: ReadBuffer,
        from: Int,
    ): Evidence {
        val n = content.limit() - from
        return http.core.evidence.capture(n.toLong(), n) { content[from + it] }
    }

    /** The content from [from] as an owned copy of at most [cap] bytes: what an `Unreadable` keeps. */
    private fun ownedContent(
        content: ReadBuffer,
        from: Int,
        cap: Int,
    ): Evidence {
        val n = content.limit() - from
        val budget = EvidenceBudget(EvidenceLimits.Default.withPerFailureBytes(maxOf(cap, 0)).withTotalBytes(maxOf(cap, 0).toLong()))
        val kept = budget.capture(n.toLong(), n) { content[from + it] }.copy()
        budget.close()
        return kept
    }

    private fun answer(): CallResult<Any> {
        val r = reception
        try {
            when (r.outcome) {
                Reception.O_NOT_PROCESSED -> return CallResult.failed(notProcessed())
                Reception.O_ANSWERED -> Unit
                else -> return CallResult.failed(interrupted(r.end))
            }
            if (r.tooLarge != 0) return CallResult.failed(ContentTooLarge(maxContent.bytes))
            val s = Status(r.status)
            val view = r.contentView()
            val from = view.position()
            if (s.statusClass != StatusClass.Successful) {
                // A call read as a result keeps the content of a failure up to its cap (an error body is often longer than the
                // 1 KiB the client lends to a failure handler); any other call keeps the client's evidence limit.
                declaredValue = NoDeclared
                val own = if (resultCap == NO_CAP) null else declaredStatuses[s.code]
                if (own is DeclaredStatus.Decoded) {
                    // The call's error type reads this status's content: the whole content, not the kept copy.
                    try {
                        declaredValue = own.decoder.decode(view, buffers)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        return CallResult.failed(
                            if (refusedContent(e)) Undecodable(e, ownedContent(view, from, resultCap)) else End.Threw(e),
                        )
                    }
                }
                val body =
                    when {
                        resultCap == NO_CAP -> evidence(view, from)
                        declaredValue !== NoDeclared -> Evidence.None
                        else -> ownedContent(view, from, resultCap)
                    }
                return CallResult.failed(if (s.asksLater) Later(s, r.hint, body) else Refused(s, body))
            }
            return try {
                CallResult.ok(decoder.decode(view, buffers))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                CallResult.failed(
                    if (refusedContent(e)) {
                        Undecodable(
                            e,
                            if (resultCap ==
                                NO_CAP
                            ) {
                                evidence(view, from)
                            } else {
                                ownedContent(view, from, resultCap)
                            },
                        )
                    } else {
                        End.Threw(e)
                    },
                )
            }
        } finally {
            r.releaseContent()
        }
    }

    /** [answer] off a main thread; cancelled before it began there, the content it was to read is released here. */
    private suspend fun answerOffMain(): CallResult<Any> =
        try {
            withContext(workOf(settings.dispatcher)) { answer() }
        } catch (e: CancellationException) {
            reception.releaseContent()
            throw e
        }

    /** A streamed 2xx, on the caller: the content to [handler] until it ends. Of the attempt it reads only the stream. */
    private suspend fun streamed(): CallResult<Any> {
        replay = ReplaySafety.Unsafe
        val stream = reception.stream
        val end =
            try {
                stream.readEach(handler)
            } catch (e: Throwable) {
                // It left: a content read whole leaves the connection reusable; else what was held is released and it ends.
                stream.close()
                if (!stream.isEnded) leave()
                throw e
            }
        return if (end == End.PeerFinished) CallResult.ok(Unit) else CallResult.failed(interrupted(end))
    }

    /** A call handled on the lane, resumed: what the handler threw, or how the content ended. */
    private fun handledOnLane(): CallResult<Any> {
        replay = ReplaySafety.Unsafe
        val handled = reception.laneHandled
        if (handled is LaneHandled.Threw) {
            leave()
            throw handled.error
        }
        val end = reception.end
        return if (end == End.PeerFinished) CallResult.ok(Unit) else CallResult.failed(interrupted(end))
    }

    internal fun lent(
        conn: Conn,
        lease: Long,
        idleFor: Long,
    ) {
        this.conn = conn
        this.lease = lease
        idleNanos = idleFor
    }

    private fun recycle() {
        // An attempt the caller left may still be read by its lane, or a run still be under way: never pooled again.
        if (abandoned != 0 || running.load() != 0) return
        conn = Slot.Vacant
        reception.rest()
        content = ReadBuffer.EMPTY_BUFFER
        decoder = Bodies.Discard
        headWanted = HeadWanted.OnFailure
        handler = NoHandler
        onLane = NoPieceHandler
        claimed.store(0)
    }

    override fun toString(): String = "Exchange(${route.method} $target, $reception)"

    private suspend inline fun <R> offMain(crossinline block: () -> R): R =
        if (onMain()) withContext(workOf(settings.dispatcher)) { block() } else block()

    @Suppress("NOTHING_TO_INLINE")
    private suspend inline fun onMain(): Boolean = isMain(currentCoroutineContext())

    private fun isMain(context: CoroutineContext): Boolean = context[ContinuationInterceptor] is MainCoroutineDispatcher

    private companion object {
        /** Nothing was tried yet. */
        const val S_WHOLE = 0

        /** [resultCap] of a call that is not read as a result. */
        const val NO_CAP = -1

        /** The first attempt ended. */
        const val S_TRIED = 1

        /** It ended on a stale connection: a fresh one is next. */
        const val S_RETRY = 2
        val NO_RESULT: CallResult<Any> = CallResult.ok(Unit)
        val BUSY = Busy(HttpBusy.Connections)
        val CLOSED = End.WeClosed(EndCode.None)
        val LOST = End.Lost(LossKind.Other)
        val NOT_PROCESSED = NotProcessed(EndCode.None)
        val NoRoute = Route(com.ditchoom.http.Method.Get, ReplaySafety.Safe)
    }
}

/** An interceptor ran its call's attempt while a run of it was still under way. */
@ExperimentalHttpApi
public class AttemptRunning : IllegalStateException() {
    override fun toString(): String = "AttemptRunning"
}

/** The server's `Keep-Alive: timeout=N` in nanoseconds, or [Pool.NO_KEEP_ALIVE]. */
internal fun keepAliveTimeout(fields: Fields): Long {
    for (i in 0 until fields.size) {
        if (!fields.name(i).text.equals(FieldNames.KeepAlive.text, ignoreCase = true)) continue
        return fields.valueBytes(i) { b, from, to -> timeoutParam(b, from, to) }
    }
    return Pool.NO_KEEP_ALIVE
}

/** The server's `Retry-After` in seconds; [RetryHint.Unstated] when absent or a date. */

private fun timeoutParam(
    b: ReadBuffer,
    from: Int,
    to: Int,
): Long {
    val key = "timeout="
    var i = from
    while (i <= to - key.length) {
        var match = true
        for (k in key.indices) {
            val c = b[i + k].toInt() or 0x20
            if (c != key[k].code) {
                match = false
                break
            }
        }
        if (match && (i == from || b[i - 1].toInt().toChar().let { it == ' ' || it == ',' || it == '\t' })) {
            var j = i + key.length
            var seconds = 0L
            var digits = 0
            while (j < to && b[j].toInt() in '0'.code..'9'.code && digits < 9) {
                seconds = seconds * 10 + (b[j] - '0'.code.toByte())
                digits++
                j++
            }
            return if (digits == 0) Pool.NO_KEEP_ALIVE else seconds * 1_000_000_000L
        }
        i++
    }
    return Pool.NO_KEEP_ALIVE
}

/** What [Exchange.readHeaded] answers: the call's outcome, the code of the final response (0 when none came) and the fields of its head. */
internal class Headed(
    val outcome: Outcome<Any>,
    val code: Int,
    val head: HeadKept,
)
