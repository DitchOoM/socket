@file:OptIn(com.ditchoom.io.InternalIoApi::class, InternalOutcomeApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.CallFailed
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldNames
import com.ditchoom.http.FieldNotAllowed
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.NotProcessed
import com.ditchoom.http.Origin
import com.ditchoom.http.RedirectChain
import com.ditchoom.http.RedirectFollower
import com.ditchoom.http.RedirectHop
import com.ditchoom.http.RedirectReply
import com.ditchoom.http.RedirectRequest
import com.ditchoom.http.Redirects
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.ResponseLost
import com.ditchoom.http.Silent
import com.ditchoom.http.Status
import com.ditchoom.http.Versions
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.api.HttpResultOr
import com.ditchoom.http.callFailed
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.requestNotSent
import com.ditchoom.http.responseLost
import com.ditchoom.http.valueBytes
import com.ditchoom.io.Begins
import com.ditchoom.io.Renewal
import com.ditchoom.io.heldUntilReturned
import com.ditchoom.io.startOwed
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.WireCode
import com.ditchoom.outcome.anotherLinkMayDo
import com.ditchoom.outcome.passes
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.TransferTotal
import com.ditchoom.sansio.after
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
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

/** Runs [build], a step of the request before it is sent. However it is left before its end (a throw, a cancel, a `return`), nobody sends the request, and the exchange goes back. */
@PublishedApi
internal inline fun Exchange.building(build: () -> Unit) {
    try {
        build()
        built()
    } catch (e: Throwable) {
        threw(e)
        throw e
    } finally {
        // Nothing is kept across [build] to know it by: a caller that waits in there has no larger frame for it.
        dropUnbuilt()
    }
}

/**
 * One call of a generated method, staged: the request target and fields ([path], [segment], [query], [header]), the
 * content ([body]), then [read] or [readResult] (the content decoded whole) or [readLent] (the content lent to a block),
 * which run the call through the client's interceptors and answer. Pooled by its [HttpOrigin] and valid from its beginning
 * until the reading returns. A binding never sees it: [HttpOrigin.call] shows it a [RequestBuilding], then a [BuiltRequest].
 *
 * It is also the call's [CallInfo] and terminal [Attempt]: one object per call in flight, reused, so a call allocates
 * only what its values need (the target text, the head, the decoded value). A connection never reaches it: the lane
 * answers one attempt's reception, and a late answer reaches no other attempt.
 */
@ExperimentalHttpApi
@PublishedApi
internal class Exchange(
    private var http: Caller,
) : CallInfo,
    Attempt<Any> {
    private val core = http.core
    private val state = core.state
    private val settings = core.settings
    private val buffers = core.buffers
    private val maxContent = settings.maxContentBytes.inWholeBytes
    private var bound = http.interceptors.wrap(this, this)
    private val life = CallLife()

    // ── the call ─────────────────────────────────────────────────────────────────────────────────────────────────
    private val draft = RequestDraft(buffers, core.userAgent)
    private val journey = RedirectJourney(core.sites, buffers)
    private val answers = AnswerReader(state, core.evidence, buffers, maxContent, core.inflaters)
    private var decoder: BodyDecoder<Any> = Bodies.Discard

    /** Where a 2xx's content goes. */
    private var delivery: Delivery = Delivery.Decoded

    /** The content lent to a block, used again by the next call. What a block kept of an earlier lending is refused by its [LentResponse]. */
    internal var content = newContent()
        private set

    /** Which lending it is, so that nothing a block kept of an earlier one reaches this one. */
    internal val lendings = Lendings()

    /** Who writes the request's content beside the call that is lent. */
    internal var writing: Writing = Writing.Not
        private set

    override var id: CallId = CallId(0)
        private set

    /** Whether the last step of the request was built to its end ([building]). */
    private var step: Built = Built.InPart
    override val replay: ReplaySafety get() = draft.replay
    override val resume: Resume get() = Resume.FromStart

    /** Which versions may carry the call, and whether it follows redirects. */
    internal var versions: Versions = settings.versions
        private set
    private var redirects: Redirects = settings.redirects

    /** Who is told what the call does; [CallMeter.Off] when nobody is. */
    internal var tracking: CallMeter = CallMeter.Off
        private set

    /** How long the call may see no progress, in nanoseconds; 0 for no limit. */
    private var silence = settings.silence.nanos()
    private var resend: Resending = core.resend
    private var refusals: RefusalKept = RefusalKept.Start

    // ── the attempts, on the caller ──────────────────────────────────────────────────────────────────────────────

    /** The connection lent to this call. */
    internal val lease = Lease()

    /** The attempt under way, or the last one: what the connection's lane writes and the caller reads once resumed. */
    private var reception = newReception()

    /** What the last attempt of this call came to: every question about it is asked here, never of the [reception], which may hold an earlier call's. */
    private var last: HopEnd = HopEnd.NotMade
        set(value) {
            field = value
            if (value is HopEnd.MayBeActedOn) acted = true
        }

    /** Whether a server may have acted on any attempt of this call: it is then never called not sent. */
    private var acted = false

    /** Whether the hop had its one retry on another connection: a field, not a frame's local. */
    private var retried = false

    /** How far a call that is read whole is without a frame of its own. */
    private var stage: Stage = Stage.Whole
    private var result: CallResult<Any> = NO_RESULT

    /** What the last run through the interceptors came to. */
    private var ran: CallResult<Any> = GAVE_UP

    /** The status an interceptor named when it answered without the network ([answered]); 0 when none did. */
    @PublishedApi internal var answeredStatus: Int = 0

    private sealed interface Stage {
        /** Nothing was tried yet. */
        object Whole : Stage

        /** The first attempt ended. */
        object Tried : Stage

        /** It ended on a stale connection: a fresh one is next. */
        object Retry : Stage

        /** Its answer is a redirect the call may follow. */
        object Redirected : Stage

        /** Its answer came packed and is being unpacked, in turns that [answers] holds the state of. */
        object Unpacking : Stage

        /** A step's field cannot be sent: [result] says so, and nothing is tried. */
        object Refused : Stage
    }

    internal fun claim(): Boolean = life.claim()

    /** Another call may have it from here. */
    internal fun free() = life.free()

    /** Not used again: its memory goes back. By whoever [claim]ed it. */
    internal fun dispose() {
        reception.discard()
        draft.release()
    }

    private sealed interface Built {
        object InPart : Built

        object Whole : Built
    }

    @PublishedApi
    internal fun built() {
        draft.refuseDotSegments()
        step = Built.Whole
    }

    /** The application's code threw [error] as the request was built, or its caller was cancelled there. */
    @PublishedApi
    internal fun threw(error: Throwable): Unit = tracking.threw(error)

    /** [building] was left. */
    @PublishedApi
    internal fun dropUnbuilt() {
        if (step === Built.InPart) neverSent()
        step = Built.InPart
    }

    /** No attempt was made and nobody reads this: its memory goes back, and no other call has it. */
    private fun neverSent() {
        // No connection had it: nobody else writes its counters.
        tracking.over(NOTHING_MORE)
        core.exchanges.drop(this)
        dispose()
    }

    /** [meter] is told what this call does, from before its request is built. */
    internal fun followedBy(meter: CallMeter) {
        tracking = meter
    }

    internal fun begin(
        by: Caller,
        route: Route,
        id: Long,
        to: Origin,
    ) {
        if (by !== http) {
            http = by
            bound = by.interceptors.wrap(this, this)
        }
        this.id = CallId(id)
        journey.begin(to)
        draft.begin(route, journey.site.authority)
        versions = settings.versions
        redirects = settings.redirects
        silence = settings.silence.nanos()
        resend = core.resend
        refusals = RefusalKept.Start
        tracking = CallMeter.Off
        last = HopEnd.NotMade
        acted = false
        answeredStatus = 0
        answers.rest()
    }

    /** What the call's own request says over the client's settings. */
    internal fun asks(
        versions: Versions,
        redirects: Redirects,
        tracking: CallMeter,
        silence: Silence = settings.silence,
    ) {
        this.versions = versions
        this.redirects = redirects
        this.tracking = tracking
        this.silence = silence.nanos()
    }

    /** Which requests this call may send again by itself, and how much of an answer that is no 2xx it keeps when a block reads the others. */
    internal fun asksOfRefusals(
        resend: Said<Resend>,
        refusals: RefusalKept,
    ) {
        this.resend =
            when (resend) {
                Said.Nothing -> core.resend
                is Said.Own -> Resending.As(resend.value)
            }
        this.refusals = refusals
    }

    /** The request's content is written while the call runs, through [flow], typed [contentType]. */
    internal fun streams(
        flow: Outflow,
        contentType: String,
    ) {
        draft.writes(flow, contentType)
        tracking.uploads(flow.total)
    }

    /** Appends [literal] to the target as it is: a path or query part checked when the API was processed. */
    public fun path(literal: String): Unit = draft.path(literal)

    /**
     * Appends [value] as one percent-encoded path segment.
     *
     * A value that makes the segment `.` or `..` is refused once the request is said, with [com.ditchoom.http.InvalidSyntax]: a server would
     * answer for another path, and no escape changes that.
     */
    public fun segment(value: CharSequence): Unit = draft.segment(value)

    /** Appends [value] as a path segment: its decimal digits. */
    public fun segment(value: Long): Unit = draft.segment(value)

    /** Appends [value], already percent-encoded, to the path; `/` stays a separator. */
    public fun rawPath(value: CharSequence): Unit = draft.rawPath(value)

    /** Adds the query parameter [name]=[value], both percent-encoded. */
    public fun query(
        name: String,
        value: CharSequence,
    ): Unit = draft.query(name, value)

    /** Adds the query parameter [name]=[value] in decimal. */
    public fun query(
        name: String,
        value: Long,
    ): Unit = draft.query(name, value)

    /**
     * Adds the field [name]: [value]. `Idempotency-Key` makes the call replay-safe.
     *
     * @throws com.ditchoom.http.InvalidSyntax when [value] is not a field value.
     * @throws FieldReserved when [name] is one the connection writes itself.
     */
    public fun header(
        name: FieldName,
        value: CharSequence,
    ): Unit = draft.header(name, value)

    /** Adds the field [name] with [value] in decimal. */
    public fun header(
        name: FieldName,
        value: Long,
    ): Unit = draft.header(name, value)

    /** The request's content: [value] written by [encoder], now (off a main thread), and kept for a retry. */
    public suspend fun <B> body(
        encoder: BodyEncoder<B>,
        value: B,
    ) {
        val memory = EncoderMemory(buffers)
        val bytes = offMain(memory::giveBack) { memory.encoded(encoder, value) }
        draft.sends(bytes, memory.origin(bytes), encoder.contentType)
        tracking.uploads(TransferTotal.Known(bytes.remaining().bytes))
    }

    /** As [start], for a call whose 2xx goes to a block. */
    @PublishedApi
    internal fun startLent(): Boolean {
        when (refusals) {
            RefusalKept.Start -> asResult()
            RefusalKept.Whole -> answers.asResult(maxContent.toInt())
        }
        lendAnew()
        return start(Bodies.Discard)
    }

    /** As [settle]: a 2xx that began is the call's answer. */
    @PublishedApi
    internal fun settleLent(context: CoroutineContext): Boolean {
        if (stage === Stage.Refused) return true
        if (stage !== Stage.Whole && HopEnd.of(reception) === HopEnd.Begun) {
            last = HopEnd.Begun
            result = STREAMING
            return true
        }
        return settle(context)
    }

    @PublishedApi
    internal suspend fun finishLent() = finish()

    /** The call as far as its head: a 2xx for the block, or its result. */
    @PublishedApi
    internal fun lentOrOver(): OpenedCall = lentOrOver(Writing.Not)

    internal fun lentOrOver(writing: Writing): OpenedCall {
        if (last === HopEnd.Begun && result is CallResult.Ok<*>) {
            this.writing = writing
            return LentResponse(this)
        }
        giveUpLent()
        return OpenedCall.Over(notLent())
    }

    /** The call is read as a result: what a failure keeps of its content, and that a success cut short has its head. */
    @PublishedApi
    internal fun asResult(): Unit = answers.asResult(settings.evidence.perFailureBytes)

    /** The statuses the call's own error type names, and how each is read. */
    @PublishedApi
    internal fun declares(statuses: Map<Int, DeclaredStatus<Any>>) {
        answers.declared = statuses
    }

    /** The next answer keeps its head's fields even when it succeeds: the call's result holds its head. */
    @PublishedApi
    internal fun asksHead() {
        answers.headWanted = HeadWanted.Always
    }

    /** What the finished call came to, as the result; takes the call's outcome. */
    @PublishedApi
    internal fun resulted(
        withHead: Boolean,
        declared: Map<Int, DeclaredStatus<Any>>,
    ): Any {
        val told = if (isWritten()) CallMeter.Off else tracking
        val came = resultedOf(withHead, declared)
        if (told !== CallMeter.Off) told.answered(came as HttpResultOr<*, *>)
        return came
    }

    /** Whether something writes the request's content beside the call, which is over only with that: [Writing] tells how it ended. */
    private fun isWritten(): Boolean = draft.content is RequestContent.Written

    private fun resultedOf(
        withHead: Boolean,
        declared: Map<Int, DeclaredStatus<Any>>,
    ): Any {
        val named = answeredStatus
        // What an interceptor named for its own answer wins over the status of an attempt it did not use.
        val status = if (named != 0) named else answeredWith()
        val sent = acted
        val succeeded = result is CallResult.Ok<*>
        if (status == 0) return unansweredResultOf(taken(), sent)
        if (status in 200..299 && !withHead && succeeded) return plainSuccessOf(taken(), status)
        if (named == 0 && status in 200..299 && last === HopEnd.Cut && !succeeded && !answers.wasTooLarge) {
            return answers.incomplete(reception).also { taken().let { } }
        }
        // The head is read from the attempt, which taken() gives back to its pool.
        val head = if (named != 0) namedHead(named) else answers.headOf(reception)
        val read = answers.declaredValue
        val chain = journey.chain
        return httpResultOf(taken(), head, withHead, declared, read, chain)
    }

    /** The status of the last attempt when a final head came, whole or cut after it; 0 when none did. */
    private fun answeredWith(): Int = if (last === HopEnd.Answered || last === HopEnd.Cut) reception.status else 0

    /** The 2xx lent, whose content a read saw end with [end]. */
    internal fun incomplete(end: End): HttpResult<Nothing> {
        val r = reception
        // A damaged packing is found by the reader: the connection may still be bringing the rest.
        return if (r.packing === Packing.None) answers.incomplete(r, r.end, r.received) else answers.incomplete(r, end, content.unpacked)
    }

    /** The first attempt sent without waiting: false when there is nothing to wait for yet. */
    @PublishedApi
    internal fun start(decoder: BodyDecoder<*>): Boolean {
        prepare(decoder)
        retried = false
        stage = Stage.Whole
        // Under interceptors the steps wait for the attempt they are asked for.
        if (bound !== this) return false
        val stepped =
            try {
                attire()
            } catch (e: Throwable) {
                // A step is the application's code, and nothing was sent.
                tracking.threw(e)
                neverSent()
                throw e
            }
        if (stepped is Stepped.Refused) {
            result = notAllowed(stepped)
            stage = Stage.Refused
            return false
        }
        if (core.stages.isNotEmpty() || journey.site.tryAcquire(this, false) !== Acquired.Got) return false
        stage = Stage.Tried
        return place()
    }

    /** The first attempt's answer, when it is this call's and [context] may decode it; false leaves it to [finish]. */
    @PublishedApi
    internal fun settle(context: CoroutineContext): Boolean {
        if (stage === Stage.Whole) return false
        if (stage === Stage.Refused) return true
        last = HopEnd.of(reception)
        if (retryFresh()) {
            stage = Stage.Retry
            return false
        }
        if (leadsOn()) {
            stage = Stage.Redirected
            return false
        }
        if (isMain(context)) return false
        result =
            try {
                // A packed content may need turns for others, which only [finish] can give; most are done at once.
                if (reception.packing !== Packing.None && !answers.start(reception, decoder)) {
                    stage = Stage.Unpacking
                    return false
                }
                if (reception.packing !== Packing.None) answers.result(reception, decoder) else answers.read(reception, decoder)
            } catch (e: Throwable) {
                unread(e)
                throw e
            }
        return true
    }

    /** What [start] and [settle] left: the interceptors or a wait for a permit, the retry, or a decode off the main thread. */
    @PublishedApi
    internal suspend fun finish() {
        try {
            result =
                when (stage) {
                    Stage.Tried -> answerOffMain()
                    Stage.Unpacking -> unpackedOnTurns()
                    Stage.Retry -> attempts()
                    Stage.Redirected -> redirected()
                    Stage.Whole -> if (bound === this) attempts() else bound.run()
                    Stage.Refused -> result
                }
        } catch (e: Throwable) {
            unread(e)
            throw e
        }
    }

    /**
     * The call is over and nobody reads its answer: an interceptor, a step or a stage threw, or its caller was cancelled, before any attempt,
     * in one or between two. Whatever had begun for the caller's block is left, and what the call holds goes back.
     */
    private fun unread(why: Throwable) {
        giveUpLent()
        answers.dropUnpacked()
        tracking.threw(why)
        // Of an attempt that ended, the content is the call's: one that was left gave it up.
        if (life.isOver) reception.releaseContent()
        result = NO_RESULT
        recycle()
    }

    /** The call's answer as an outcome, which whoever follows it is told; the exchange goes back to its pool. */
    @PublishedApi
    internal fun take(): Outcome<Any, CallFailed> {
        val told = tracking
        if (told === CallMeter.Off) return taken()
        val status = if (answeredStatus != 0) answeredStatus else answeredWith()
        val answer = taken()
        told.answered(answer, status)
        return answer
    }

    private fun taken(): Outcome<Any, CallFailed> {
        val answered = result
        result = NO_RESULT
        val sent = acted
        recycle()
        // Not a fold of the outcome: that lends a failure's evidence to its block and takes it back when the block ends.
        return when (answered) {
            is CallResult.Ok<Any> -> Outcome.ok(answered.value)
            is CallResult.Failed -> Outcome.failed(callFailed(answered.failure, sent))
        }
    }

    private fun prepare(decoder: BodyDecoder<*>) {
        this.decoder = decoder
        draft.finish()
    }

    /** An attempt begins: its fields are complete with what the steps say now, and its [reception] carries the request. */
    private fun attire(): Stepped {
        val stepped = draft.step(http.steps, this)
        if (stepped === Stepped.Ready) carry(if (reception.isReusable) reception else freshReception(), draft.content)
        return stepped
    }

    private fun notAllowed(stepped: Stepped.Refused): CallResult<Any> = CallResult.failed(FieldNotAllowed(stepped.name))

    /** The next attempts of [to] are this call's, and send [content]. */
    private fun carry(
        to: Reception,
        content: RequestContent,
    ) {
        to.serve(delivery, tracking, redirects)
        to.carry(draft.head, content, answers.headWanted, draft.coding)
    }

    // ── Attempt ──────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * Sent again whatever the method when the server did not act on it; when replay-safe if it may have, or never heard, and only when that is
     * known to pass: the kind says it, and nothing here goes by the kind alone.
     */
    override fun repeat(why: Failure): Repeat =
        when (why) {
            // The last hop. Another run is the call's own request again, so what a server may have acted on before it (the POST that a
            // redirect answered) would be done twice.
            is NotProcessed -> if (acted) Repeat.WhenSafe else Repeat.Always
            // Went silent after the request left: the server may be acting on it still; asking again is the application's word.
            is Silent, is End.ByUs -> Repeat.Never
            is End.Lost -> if (why.anotherLinkMayDo) Repeat.WhenSafe else Repeat.Never
            // Another connection may do better, whatever this one ended with.
            is End.ByPeer, is End.Broke -> Repeat.WhenSafe
            else -> if (why.kind.passes) Repeat.WhenSafe else Repeat.Never
        }

    /**
     * One try through the interceptors: once more on a fresh connection when a reused one failed in a way that allows it.
     *
     * @throws AttemptRunning when a run of this call is still under way: one call answers one response at a time.
     */
    override suspend fun run(): CallResult<Any> {
        if (!life.beginRun()) throw AttemptRunning()
        try {
            retried = false
            if (last !== HopEnd.NotMade) {
                // What an earlier run let go of a written content cannot be said again: its answer stands.
                if (!isRepeatable()) return ran
                giveUpBegun()
                again()
            }
            val stepped = attire()
            if (stepped is Stepped.Refused) return notAllowed(stepped).also { ran = it }
            ran = GAVE_UP
            return attempts().also { ran = it }
        } finally {
            // Its interceptors have it again: to answer, or to wait and run it once more. A success is on its way to the caller.
            if (ran !is CallResult.Ok<*>) tracking.waits(CallWord.FOR_APP)
            if (life.endRun()) giveBack()
        }
    }

    /** Another run is the call's own request again, wherever redirects had led the one before. */
    private fun again() {
        tracking.waits(CallWord.FOR_APP)
        journey.restart()
        draft.restart()
    }

    /** The run before may have begun a 2xx for the caller's block, or its lane may still begin one: that content is given up, and this run has its own. */
    private fun giveUpBegun() {
        val to = delivery
        if (to !is Delivery.ToBlock) return
        to.content.leave()
        if (last === HopEnd.Begun) leave()
        // The lane of an attempt that was left may be in its answer's head, and says the rest to the content it began to say it to.
        if (life.hasLeft) content = newContent()
        lendAnew()
    }

    /**
     * One hop, inlined into the one frame that runs it ([finish]'s, or [run]'s under interceptors): taking a
     * connection and answering suspend only when they must wait (a permit, a dial, a decode moved off a main thread), so a call
     * on an idle pooled connection suspends once, for its response. [last] says what the hop came to.
     */
    @Suppress("NOTHING_TO_INLINE")
    private suspend inline fun hop() {
        // Only `this` is live across the suspension for the response, so the frame holding it stays small.
        while (true) {
            var got = journey.site.tryAcquire(this, retried)
            if (got === Acquired.MustWait) {
                got =
                    try {
                        journey.site.acquire(this, retried)
                    } catch (e: CancellationException) {
                        leaveUnseated()
                        throw e
                    }
            }
            if (got === Acquired.Forgotten) {
                journey.lookUpAgain()
                continue
            }
            if (got !== Acquired.Got) {
                last = HopEnd.NoConnection(whyNot(got))
                return
            }
            if (place()) {
                try {
                    suspendCancellableCoroutine(::submit)
                } catch (e: CancellationException) {
                    leave()
                    throw e
                }
            }
            last = HopEnd.of(reception)
            // A streamed 2xx resumes at its head: the lane still writes the attempt's state, so only the stream is read.
            if (last === HopEnd.Begun || !retryFresh()) return
        }
    }

    private fun whyNot(got: Acquired): Failure =
        when (got) {
            is Acquired.Refused -> got.why
            Acquired.Busy -> BUSY
            else -> state.refusal()
        }

    /** The call's hops, and its answer. Every send goes through the client's stages: with none, and no redirect, that is one [hop]. */
    @Suppress("NOTHING_TO_INLINE")
    private suspend inline fun attempts(): CallResult<Any> {
        if (core.stages.isNotEmpty()) return chained()
        hop()
        return if (leadsOn()) redirected() else answered()
    }

    @Suppress("NOTHING_TO_INLINE")
    private suspend inline fun answered(): CallResult<Any> {
        if (last is HopEnd.NoConnection) return notConnected()
        if (last === HopEnd.Begun) {
            // The block reads it: that it came is the answer.
            return STREAMING
        }
        return if (onMain() || reception.packing !== Packing.None) answerOffMain() else answers.read(reception, decoder)
    }

    private fun notConnected(): CallResult<Any> {
        val end = last
        return CallResult.failed(if (end is HopEnd.NoConnection) end.why else state.refusal())
    }

    // ── the chain above one hop ──────────────────────────────────────────────────────────────────────────────────

    /** Whether the last attempt's answer is a redirect this call may follow. */
    private fun leadsOn(): Boolean = redirects !== Redirects.Off && !journey.isUnderWay && leadsOn(answeredWith())

    /** The first answer was a redirect: the follower goes on from it. */
    private suspend fun redirected(): CallResult<Any> {
        val asked = journey.asked(draft)
        return arrived(follower().continueFrom(HopReply(this), asked))
    }

    /** The call with every hop, the first too, going through the stages. */
    private suspend fun chained(): CallResult<Any> = arrived(follower().send(journey.asked(draft)))

    /** The follower over this call's hops, each going through the client's stages. */
    private fun follower(): RedirectFollower {
        val hop = core.stages.foldRight(RedirectHop { send(it) }) { stage, next -> RedirectHop { stage.send(it, next) } }
        return RedirectFollower({ Outcome.ok(hop) }, buffers, core.dials.clock, redirects, core::withheld)
    }

    private suspend fun arrived(outcome: Outcome<RedirectReply, CallFailed>): CallResult<Any> =
        outcome.fold(
            { reply ->
                journey.arrived(reply)
                answered()
            },
            { why ->
                if (acted) journey.broke()
                CallResult.failed(why)
            },
        )

    /** One hop of [request], whichever origin it goes to: what the follower and the stages end in. */
    internal suspend fun send(request: RedirectRequest): Outcome<RedirectReply, CallFailed> {
        if (request.fields !== draft.fields) {
            journey.hop(request, draft)
            carry(if (reception.isReusable) reception else freshReception(), draft.content)
        }
        retried = false
        hop()
        return when (val end = last) {
            is HopEnd.NoConnection -> Outcome.failed(requestNotSent(end.why))
            HopEnd.Answered, HopEnd.Cut, HopEnd.Begun -> Outcome.ok(HopReply(this))
            // Whether the server may have acted on the attempt is the hop's end: it names the type of the answer.
            HopEnd.NotMade, HopEnd.NotProcessed -> Outcome.failed(requestNotSent(answers.unanswered(reception)))
            HopEnd.Unanswered, HopEnd.Left -> Outcome.failed(responseLost(answers.unanswered(reception)))
        }
    }

    /** The head of the answer a hop got, for the follower. */
    internal fun hopHead(): ResponseHead = answers.headOf(reception)

    internal fun releaseHop() {
        if (!life.hasLeft) reception.releaseContent()
    }

    /** Whether to try once more, on another connection: the first try's failed in a way that allows it. */
    private fun retryFresh(): Boolean {
        if (retried) return false
        val r = reception
        // The server may have acted on a request that went silent: only the application says whether to ask again.
        if (r.isSilent) return false
        when {
            certainlyNotActedOn(r) -> Unit
            asksForAnotherConnection(r) -> Unit
            mayRepeat(r) -> core.resent(draft.head.method, r.end.asEnd())
            else -> return false
        }
        r.releaseContent()
        retried = true
        return true
    }

    /** The server provably did not act on the attempt, and another connection may carry it. A writer asked for its content cannot say it again. */
    private fun certainlyNotActedOn(r: Reception): Boolean {
        if (last !== HopEnd.NotProcessed) return false
        if (!isRepeatable()) return false
        // A connection of its own that never came up is the dial's failure, not a request to place again.
        return if (lease.on is SharedConnection) r.end is NotProcessed else lease.isReused && r.end is End
    }

    /**
     * The server would not serve the request on this connection, and so did not act on it: 421 (RFC 9110 section 15.5.20) wants another
     * connection, HTTP_1_1_REQUIRED (RFC 9113 section 7) and H3_VERSION_FALLBACK (RFC 9114 section 8.1) one that speaks HTTP/1.1. A server that
     * acts on a request and says so all the same has it twice, a POST too; browsers take that risk as well. The origin's shared connection takes no more calls.
     */
    private fun asksForAnotherConnection(r: Reception): Boolean {
        if (!isRepeatable()) return false
        val on = lease.on
        val misdirected = last === HopEnd.Answered && Status(r.status) == Status.MisdirectedRequest
        val end = r.end
        val code =
            when (end) {
                is End.PeerReset -> end.code
                is End.PeerClosed -> end.code
                else -> EndCode.None
            }
        val http11 = last === HopEnd.Unanswered && wantsHttp11(on, code)
        if (!misdirected && !http11) return false
        if (http11 && versions is Versions.Only) return false
        if (http11) journey.site.http11Only()
        if (on is SharedConnection) on.retire()
        return true
    }

    private fun wantsHttp11(
        on: Slot,
        code: EndCode,
    ): Boolean =
        code == H2Code.Http11Required ||
            (code is WireCode && code.wire == H3_VERSION_FALLBACK && on is SharedConnection && on.connection.version == HttpVersion.Http3)

    /** Whether the request's content can still be said whole. */
    private fun isRepeatable(): Boolean {
        val content = draft.content
        return content !is RequestContent.Written || content.outflow.isUntouched
    }

    /** The connection ended under a request it may have delivered, and the client may repeat this one all the same ([Resend]). */
    private fun mayRepeat(r: Reception): Boolean {
        if (r.outcome != Reception.O_ENDED || !lease.isReused || r.heard || draft.content is RequestContent.Written) return false
        if (!endedByConnection(r.end)) return false
        val method = draft.head.method
        return when (val may = resend) {
            Resending.ReplaySafe -> replay == ReplaySafety.Safe
            is Resending.As ->
                when (may.chosen) {
                    Resend.SafeMethods ->
                        draft.content === RequestContent.None && (method == Method.Get || method == Method.Head || method == Method.Options)
                    Resend.Never -> false
                }
        }
    }

    /**
     * Whether [end] is the connection's, not a reset of this one stream (which has a code). An end of this side's own is the connection's too:
     * the caller is still here (one that left asks for nothing more), so what ended was the connection it was lent, for a reason that is not its
     * own. Only the client's own end is asked for, and nothing is sent again then.
     */
    private fun endedByConnection(end: Failure): Boolean =
        when (end) {
            is End.PeerReset -> end.code !is WireCode
            is End.WeReset -> end.code !is WireCode && !state.isClosed
            is End.ByUs -> !state.isClosed
            else -> true
        }

    /** Begins the attempt and takes the lent connection's one place: false, the attempt not processed, when it could not. */
    private fun place(): Boolean {
        val on = lease.on
        if (on !is Carrier) return false
        if (!reception.isReusable) carry(freshReception(), draft.content)
        reception.silenceNs = silence
        val shared = on is SharedConnection
        tracking.placed(if (on is SharedConnection) on.connection.version else HttpVersion.Http11, shared, reception.hasContent)
        val turn = reception.begin(id.raw, lease.token)
        val sends = draft.content
        if (sends is RequestContent.Whole) tracking.sendsAgain(sends.bytes.remaining().toLong())
        if (on.place(reception, turn, lease.token)) return true
        reception.notPlaced()
        on.unplaced(lease.token)
        return false
    }

    /** The reception of an attempt after one the caller left. */
    private fun freshReception(): Reception {
        reception.discard()
        return newReception().also { reception = it }
    }

    private fun newReception(): Reception =
        Reception(state, buffers, maxContent) {
            // Under interceptors the call may go on: how it ends is told where it does.
            if (bound === this) {
                tracking.cancelled()
                tracking.over(CALLER_LEFT)
            }
            leave()
        }

    /** Waits for the place [place] took: on the lane, the response's end, or the session's, resumes [cont]. */
    @PublishedApi
    internal fun submit(cont: CancellableContinuation<Unit>) {
        state.pause(Pool.BEFORE_SUBMIT)
        reception.submit(cont)
    }

    /** The caller left the attempt: the connection is ended, what was held is released, and this is not pooled again. */
    private fun leave() {
        val r = reception
        last = HopEnd.Left
        if (delivery is Delivery.ToBlock) content.leave()
        // Told by the cancel itself, and again where the wait was.
        if (r.isLeft) return
        r.owns(journey.giveUpFields())
        r.owns(draft.giveUpFields(goesOn = bound !== this))
        r.owns(draft.giveUpContent(goesOn = bound !== this))
        r.leave()
        abandon()
    }

    /**
     * The caller left as it waited for a connection (a dial, a free connection of the pool, the race for HTTP/3): no connection has the
     * attempt and none is to release it, so what the call holds goes back here, and this is not pooled again.
     */
    private fun leaveUnseated() {
        val r = reception
        last = HopEnd.Left
        if (delivery is Delivery.ToBlock) content.leave()
        r.owns(journey.giveUpFields())
        r.owns(draft.giveUpFields(goesOn = bound !== this))
        r.owns(draft.giveUpContent(goesOn = bound !== this))
        r.discard()
        abandon()
    }

    private fun abandon() {
        life.leave()
        core.exchanges.drop(this)
    }

    // ── the caller, after the attempt ─────────────────────────────────────────────────────────────────────────────

    /** The answer read off a main thread; cancelled before it began there, the content it was to read is released here. */
    private suspend fun answerOffMain(): CallResult<Any> {
        if (reception.packing !== Packing.None && !onMain()) return answers.readTurning(reception, decoder)
        return try {
            withContext(workOf(settings.dispatcher)) {
                if (reception.packing !== Packing.None) answers.readTurning(reception, decoder) else answers.read(reception, decoder)
            }
        } catch (e: CancellationException) {
            reception.releaseContent()
            throw e
        }
    }

    /** A packed content that [settle] began: unpacked on, with a turn for others after each stretch, where the caller is. */
    private suspend fun unpackedOnTurns(): CallResult<Any> {
        answers.turns()
        return answers.result(reception, decoder)
    }

    // ── a 2xx lent to the caller's block ─────────────────────────────────────────────────────────────────────────

    /** The content is this run's: the exchange's own again, or a new one while the lane of another run may still write that, or a read still have it. */
    private fun lendAnew() {
        when (content.renew()) {
            Renewal.Renewed -> Unit
            Renewal.InUse -> content = newContent()
        }
        delivery = content.delivery
    }

    private fun newContent() = ExchangeContent(this, core.pipes.factory, core.dials.clock, core.inflaters)

    private fun giveUpLent() {
        val to = delivery
        if (to is Delivery.ToBlock) to.content.leave()
        if (last === HopEnd.Begun) leave()
    }

    @Suppress("UNCHECKED_CAST")
    private fun notLent(): HttpResult<Nothing> =
        when (val answer = resulted(false, emptyMap()) as HttpResult<Any>) {
            // An interceptor's own value has no response for the block to read.
            is HttpResult.Success -> HttpResult.noResponse(ResponseLost.ConnectionEnded(End.Threw(IllegalStateException(NOTHING_TO_READ))))
            else -> answer as HttpResult<Nothing>
        }

    internal val lentStatus: Status get() = Status(reception.status)

    /** The head of the 2xx being lent, for the block of [response]. */
    internal fun lentHead(response: LentResponse): LentHead =
        LentHead(lentStatus, reception.version, reception.keptHead(), reception.packing, response)

    /** The redirects that led to the answer. */
    internal fun chain(): RedirectChain = journey.chain

    /**
     * The block is over with the content: a content that came whole leaves the connection reusable, any other ends its stream. A read on its
     * way to its turn keeps the content for good, as one that has its turn does ([lendAnew]); a copy of the head under way, the head's octets.
     */
    internal fun lentOver() {
        val content = content
        when (lendings.over()) {
            Renewal.Renewed -> content.shown = Shown.NotYet
            Renewal.InUse -> {
                this.content = newContent()
                reception.leaveHead()
            }
        }
        content.leave()
        if (content.isOver) return recycle()
        if (lease.on is Conn && draft.content !is RequestContent.Written && content.isNearlyOver()) {
            readOn(content)
        } else {
            leave()
            tracking.over(CALLER_LEFT)
        }
        journey.close()
    }

    /**
     * The little that is left of the content comes in by itself and is dropped, and the HTTP/1.1 connection is then used again; nobody waits.
     * One whose server does not send it soon is closed. This exchange is the connection's until then, so it is not used again.
     */
    private fun readOn(content: LentContent) {
        abandon()
        val r = reception
        r.owns(journey.giveUpFields())
        r.owns(draft.giveUpFields(goesOn = false))
        r.owns(draft.giveUpContent(goesOn = false))
        val clock = core.dials.clock
        core.scope.startOwed(begins = Begins.WhileActive, work = {
            clock.sleepUntil(clock.now().after(LEFTOVER_WITHIN))
            if (!content.isOver) r.cut()
        }) { r.discard() }
    }

    /** The call is over, whichever way: every ending comes through here, and what it holds goes back once. A run still under way does it as it ends. */
    private fun recycle() {
        if (life.endCall()) giveBack()
    }

    private fun giveBack() {
        // An attempt the caller left may still be read by its lane, and a run may have outlived its call: never pooled again.
        tracking.over(lastEnd())
        if (!life.isOver) {
            journey.close()
            if (life.hasLeft) return reception.discard()
            core.exchanges.drop(this)
            return dispose()
        }
        lease.over()
        journey.close()
        tracking = CallMeter.Off
        reception.rest()
        draft.rest()
        decoder = Bodies.Discard
        answers.rest()
        ran = GAVE_UP
        delivery = Delivery.Decoded
        writing = Writing.Not
        core.exchanges.giveBack(this)
    }

    /** How the call's transfers ended, for its counters: as the answer it was given did, or left, or with none. */
    private fun lastEnd(): End =
        when (last) {
            HopEnd.Answered, HopEnd.Cut -> reception.end.asEnd()
            HopEnd.Left -> CALLER_LEFT
            HopEnd.Begun, HopEnd.Unanswered, HopEnd.NotMade, HopEnd.NotProcessed, is HopEnd.NoConnection -> NOTHING_MORE
        }

    override fun toString(): String = "Exchange($draft, $reception)"

    /** [block], off a main thread. What it made goes to [lost] when the caller is cancelled as it comes back and never gets it. */
    private suspend inline fun <R> offMain(
        noinline lost: (R) -> Unit,
        crossinline block: () -> R,
    ): R =
        if (onMain()) {
            heldUntilReturned<R, R>({ lost(it) }) { hold -> withContext(workOf(settings.dispatcher)) { block().also { hold(it) } } }
        } else {
            block()
        }

    @Suppress("NOTHING_TO_INLINE")
    private suspend inline fun onMain(): Boolean = isMain(currentCoroutineContext())

    private fun isMain(context: CoroutineContext): Boolean = context[ContinuationInterceptor] is MainCoroutineDispatcher

    private companion object {
        /** RFC 9114 section 8.1. The client has no HTTP/3 of its own: a connector brings it. */
        const val H3_VERSION_FALLBACK = 0x0110L

        val NO_RESULT: CallResult<Any> = CallResult.ok(Unit)

        /** A run its interceptor left. */
        val GAVE_UP: CallResult<Any> = CallResult.failed(End.WeReset(EndCode.None))
        val STREAMING: CallResult<Any> = CallResult.ok(Unit)

        /** How long an HTTP/1.1 connection may take for the last few bytes of a content nobody reads. */
        val LEFTOVER_WITHIN = 1.seconds

        /** A call that ended with no connection's say in it. */
        val NOTHING_MORE: End = End.WeFinished
        val CALLER_LEFT: End = End.WeReset(EndCode.None)
        val BUSY = Busy(HttpBusy.Connections)
    }
}

private const val NOTHING_TO_READ = "an interceptor answered a call whose response its caller's block reads"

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
