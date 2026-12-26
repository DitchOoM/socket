@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNames
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Later
import com.ditchoom.http.NotProcessed
import com.ditchoom.http.Refused
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.ResponseTooLarge
import com.ditchoom.http.RetryHint
import com.ditchoom.http.Status
import com.ditchoom.http.StatusClass
import com.ditchoom.http.Undecodable
import com.ditchoom.http.api.HttpResult
import com.ditchoom.io.keptMemory
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.EvidenceBudget
import com.ditchoom.outcome.EvidenceLimits
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.OriginalSize
import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.Unavailable
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.asEnd
import com.ditchoom.sansio.call.CallResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.yield

/** What a call makes of its last attempt's [Reception], once that is the caller's: the value, the failure with its evidence, the head. */
internal class AnswerReader(
    private val state: PoolState,
    private val client: EvidenceBudget,
    private val buffers: BufferFactory,
    private val maxContent: Long,
    inflaters: Inflaters,
) {
    /** What the call wants kept of the answer. */
    private sealed interface Reads {
        /** The value, or a failure with the client's own evidence limits. */
        object Value : Reads

        /** A result: a failure keeps up to [cap] bytes of its content. */
        class Result(
            val cap: Int,
        ) : Reads
    }

    private var reads: Reads = Reads.Value
    private var usual = Reads.Result(0)

    /** The statuses the call's own error type declares, with how each is read; empty for a call with none. */
    var declared: Map<Int, DeclaredStatus<Any>> = emptyMap()

    /** What the answer's declared status read from its content, or [NoDeclared]. */
    var declaredValue: Any = NoDeclared
        private set

    /** Which answers keep their head. */
    var headWanted: HeadWanted = HeadWanted.OnFailure

    fun rest() {
        reads = Reads.Value
        declared = emptyMap()
        declaredValue = NoDeclared
        headWanted = HeadWanted.OnFailure
        content.rest()
    }

    /** Whether there was more of the last answer than the client holds, however its connection ended after that. */
    val wasTooLarge: Boolean get() = content.how === ContentCame.TooMuch

    /** The call is read as a result: a failure keeps up to [cap] bytes, and a success cut short has its head. */
    fun asResult(cap: Int) {
        if (usual.cap != cap) usual = Reads.Result(cap)
        reads = usual
        headWanted = HeadWanted.IfCut
    }

    /** The content of the answer being read, unpacked when it came packed. */
    private val content = WholeContent(buffers, inflaters, maxContent)

    /**
     * The answer, read by [decoder] when it is a 2xx. The content is released. A content that came packed is read with [readTurning], where
     * unpacking can give others a turn; this one never waits.
     */
    fun read(
        r: Reception,
        decoder: BodyDecoder<Any>,
    ): CallResult<Any> {
        if (!start(r, decoder)) while (!content.more()) Unit
        return result(r, decoder)
    }

    /**
     * Opens the content of [r] for [decoder]: true when it is all there. False when it came packed and unpacking was left for [turns], at a
     * point where others are to have a turn (a cancel and a timeout count): a bounded amount of packed bytes AND of unpacked ones between two.
     */
    fun start(
        r: Reception,
        decoder: BodyDecoder<Any>,
    ): Boolean {
        try {
            content.open(r, asItCame = isDropped(r, decoder))
        } catch (e: Throwable) {
            drop(r)
            throw e
        }
        return content.isOpen
    }

    /** The unpacking that [start] left, in turns. */
    suspend fun turns() {
        while (!content.more()) yield()
    }

    /** [read] that gives others their turns. */
    suspend fun readTurning(
        r: Reception,
        decoder: BodyDecoder<Any>,
    ): CallResult<Any> {
        try {
            if (!start(r, decoder)) turns()
        } catch (e: Throwable) {
            drop(r)
            throw e
        }
        return result(r, decoder)
    }

    /** The answer, with its content open: read by [decoder] when it is a 2xx. The content is released. */
    fun result(
        r: Reception,
        decoder: BodyDecoder<Any>,
    ): CallResult<Any> =
        try {
            answered(r, decoder)
        } finally {
            drop(r)
        }

    /** What an unpacking left in the middle, and what it made, go back. */
    fun dropUnpacked() = content.close()

    /** The content is not read: what was unpacked of it and what the answer holds of it go back. */
    fun drop(r: Reception) {
        content.close()
        r.releaseContent()
    }

    private fun answered(
        r: Reception,
        decoder: BodyDecoder<Any>,
    ): CallResult<Any> {
        // A "no" cut after its head is still that answer, read as a result: its evidence says it is not all of it.
        val evenCut = reads is Reads.Result && r.status >= 300
        // This side cut it at the bound: that is why it is not whole.
        if (content.how === ContentCame.TooMuch && !evenCut) return CallResult.failed(tooLarge(r))
        if (r.outcome != Reception.O_ANSWERED && !(evenCut && r.outcome == Reception.O_ENDED)) return CallResult.failed(unanswered(r))
        val status = Status(r.status)
        return if (status.statusClass == StatusClass.Successful) decoded(r, decoder) else refused(r, status)
    }

    /** Whether nobody looks at the content: a success that came whole, for a caller that discards it. */
    private fun isDropped(
        r: Reception,
        decoder: BodyDecoder<Any>,
    ): Boolean = decoder === Bodies.Discard && r.outcome == Reception.O_ANSWERED && Status(r.status).statusClass == StatusClass.Successful

    /** There is more of it than a decoder is given: the bound, and the start of what came. */
    private fun tooLarge(r: Reception): Failure {
        val view = content.view
        return ResponseTooLarge(maxContent.bytes, kept(r, view, view.position()))
    }

    private fun decoded(
        r: Reception,
        decoder: BodyDecoder<Any>,
    ): CallResult<Any> {
        val view = content.view
        val from = view.position()
        val came = content.how
        if (came is ContentCame.Damaged) return CallResult.failed(Undecodable.Corrupt(came.why, kept(r, view, from)))
        return try {
            CallResult.ok(decoder.decode(view, buffers))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            CallResult.failed(threw(e, r, view, from))
        }
    }

    private fun refused(
        r: Reception,
        status: Status,
    ): CallResult<Any> {
        val view = content.view
        val from = view.position()
        declaredValue = NoDeclared
        val own = if (reads === Reads.Value) null else declared[status.code]
        if (own is DeclaredStatus.Decoded) {
            val came = content.how
            if (came is ContentCame.Damaged) return CallResult.failed(Undecodable.Corrupt(came.why, kept(r, view, from)))
            // The call's error type reads this status's content: the whole content, not the kept copy.
            try {
                declaredValue = own.decoder.decode(view, buffers)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                return CallResult.failed(threw(e, r, view, from))
            }
        }
        val body = if (declaredValue !== NoDeclared) Evidence.None else kept(r, view, from)
        return CallResult.failed(if (status.asksLater) Later(status, r.hint, body) else Refused(status, body))
    }

    /** A decoder threw [e]: the content's fault, with what was kept of it, or its own. */
    private fun threw(
        e: Throwable,
        r: Reception,
        content: ReadBuffer,
        from: Int,
    ): Failure = if (refusedContent(e)) Undecodable.WrongFormat(e, kept(r, content, from)) else End.Threw(e)

    /** What is kept of [content] from [from] on: within the client's evidence limits, or for a result an owned copy up to its cap. */
    private fun kept(
        r: Reception,
        content: ReadBuffer,
        from: Int,
    ): Evidence {
        val n = content.limit() - from
        val cap =
            when (val reads = reads) {
                Reads.Value -> return client.capture(sizeOf(r, n), n) { content[from + it] }
                is Reads.Result -> maxOf(reads.cap, 0)
            }
        val whole = sizeOf(r, n)
        val budget = EvidenceBudget(EvidenceLimits.Default.withPerFailureBytes(cap).withTotalBytes(cap.toLong()))
        val kept = budget.capture(whole, n) { content[from + it] }.copy()
        budget.close()
        return kept
    }

    /**
     * How big the content was of which [n] bytes came: what a cut or a bound left out is not known, but a bound of ours left out one byte at
     * least, which tells it from a content the server cut.
     */
    private fun sizeOf(
        r: Reception,
        n: Int,
    ): OriginalSize {
        if (content.how === ContentCame.TooMuch) return OriginalSize.AtLeast(n + 1L)
        val isWhole = r.outcome == Reception.O_ANSWERED && content.how === ContentCame.Whole
        return if (isWhole) OriginalSize.Exactly(n.toLong()) else OriginalSize.AtLeast(n.toLong())
    }

    /**
     * The head of the response [r] holds: the one place the result mapping takes a head from the client. The lane kept its fields for a
     * failure and for a call that asked ([headWanted]), in garbage-collected memory ([keptMemory]) because the application may keep the
     * result for as long as it likes and nobody frees it. Where the lane kept none, the head holds the status and the retry hint only.
     */
    fun headOf(r: Reception): ResponseHead {
        val status = Status(r.status)
        return when (val kept = r.keptHead()) {
            is HeadKept.Of, is HeadKept.Octets -> ResponseHead(status, r.version, kept.toFields(r.packing))
            HeadKept.None ->
                when (val hint = r.hint) {
                    is RetryHint.After -> {
                        val fields = FieldList(keptMemory())
                        fields.add(FieldNames.RetryAfter, hint.delay.inWholeSeconds.toString())
                        ResponseHead(status, r.version, fields)
                    }
                    RetryHint.Unstated -> ResponseHead(status, r.version, Fields.Empty)
                }
        }
    }

    /** The 2xx whose content was cut: its head, copied to outlive the call, and how far it came. Of the answer that was [read] last. */
    fun incomplete(r: Reception): HttpResult<Nothing> = incomplete(r, r.end, content.size)

    /** The 2xx whose content ended with [end] after [received] bytes, unpacked ones when it came packed: a caller that goes on with a range counts those. */
    fun incomplete(
        r: Reception,
        end: Failure,
        received: Long,
    ): HttpResult<Nothing> = HttpResult.Incomplete(headOf(r), interrupted(end), received.bytes)

    /** Why [r]'s attempt has no answer. */
    fun unanswered(r: Reception): Failure {
        val fault = r.fault
        return when {
            fault is Fault.Is -> fault.why
            r.outcome == Reception.O_NOT_PROCESSED -> notProcessed(r)
            else -> interrupted(r.end)
        }
    }

    /** A request nothing of which was sent: what the dial said when no link was made, else that it was not acted on. */
    private fun notProcessed(r: Reception): Failure {
        if (state.isClosed) return CLOSED
        return when (val e = r.end) {
            is End -> NOT_PROCESSED
            is Unavailable, is Rejected -> e
        }
    }

    /** A request cut by [end]: that end. One this side ended to retire the connection is no choice of the caller's: lost. */
    fun interrupted(end: Failure): End {
        if (state.isClosed) return CLOSED
        val e = end.asEnd()
        return if (e is End.ByUs) LOST else e
    }

    private companion object {
        val CLOSED = End.WeClosed(EndCode.None)
        val LOST = End.Lost(LossKind.Other)
        val NOT_PROCESSED = NotProcessed(EndCode.None)
    }
}

/** An interceptor's own answer of [status]: a head that holds nothing else. */
internal fun namedHead(status: Int): ResponseHead = ResponseHead(Status(status), HttpVersion.Http11, Fields.Empty)
