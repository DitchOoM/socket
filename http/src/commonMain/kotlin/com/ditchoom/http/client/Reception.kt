@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, InternalIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.forEachRunInPlace
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.buffer.pool.runCountOf
import com.ditchoom.http.BodyBound
import com.ditchoom.http.BodySent
import com.ditchoom.http.ContentLengthMismatch
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNames
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.NamedFields
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.Redirects
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.RequestUnfinished
import com.ditchoom.http.RetryHint
import com.ditchoom.http.Silent
import com.ditchoom.http.SilentWait
import com.ditchoom.http.Status
import com.ditchoom.http.StatusClass
import com.ditchoom.http.TooManyInterimHeads
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.nameIs
import com.ditchoom.http.retryAfter
import com.ditchoom.http.stopsRequestContent
import com.ditchoom.http.valueBytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.pipe.ReadTurns
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.TransferTotal
import com.ditchoom.sansio.ownedCopy
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletionHandler
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.nanoseconds

/** Who a connection's lane answers: an attempt's [Reception], or nobody. */
internal sealed interface Receiver {
    object Nobody : Receiver
}

/**
 * One attempt of a call as its connection's lane sees it: the request it sends, the response as it arrives, and the
 * caller who waits. Every call from the lane carries the [Turn] it is for, and one that is late (the attempt is over,
 * whatever came after) is refused and counted ([Pool.refusedLate]) before it touches anything.
 *
 * Reused for the next attempt only when the lane finished with it and its caller stayed ([isReusable]). An attempt its
 * caller left keeps its reception for good: the lane may still be inside it, and can reach no other attempt through it.
 */
internal class Reception(
    private val pool: PoolState,
    private val buffers: BufferFactory,
    private val maxContent: Long,
    /** The caller was cancelled as it waited: whoever made this leaves it, in the canceller's thread. */
    private val cancelledIn: (Reception) -> Unit = { it.leave() },
) : Receiver,
    ServersTurn {
    private val handover = Handover()

    /** [Unasked] until the caller waits, then the caller, then [Answered]: whoever takes the caller out resumes it. */
    private val waiter = AtomicReference<Continuation<Unit>>(Unasked)

    // ── the attempt: written by the caller before the lane can see it ────────────────────────────────────────────

    private var turn = Turn(0)
    private var placement: Placement = NotPlaced
    private var lease = 0L
    private var seq = Seq(0)
    private var call = 0L

    /** Where the content of a 2xx goes. */
    private var delivery: Delivery = Delivery.Decoded
    private var content: RequestContent = RequestContent.None

    var head: RequestHead = NoHead
        private set

    val hasContent: Boolean get() = content !== RequestContent.None

    /** Which answers keep their head's fields: a failure's always, a success's when the call asked. */
    private var wanted: HeadWanted = HeadWanted.OnFailure

    /** Whether the client asked for a packed content, and so unpacks it. */
    private var coding: CodingAsked = CodingAsked.ByApp

    /** How the answer's content comes, once its final head did. */
    var packing: Packing = Packing.None
        private set

    /** The most bytes of the answer's content that are taken from the connection to be read whole. */
    private var most = maxContent

    /** The fields of the answer's head, in managed memory, when [wanted] says to keep them. */
    private var kept: HeadKept = HeadKept.None

    /** Request fields that are this reception's to release ([owns]). */
    private var owned: List<FieldList> = emptyList()
    private var ownedContent = RequestContent.Whole()

    private var again = HeadKept.Octets(HeadOctets(buffers))

    /** What [head] kept of the last answer's fields, as the connection brought them ([toFields]); valid until the next [begin]. */
    fun keptHead(): HeadKept = kept

    /** Somebody may still copy what [keptHead] answered: its octets are given back by the last who does, and the next answer's go elsewhere. */
    fun leaveHead() {
        kept = HeadKept.None
        again.leave()
        again = HeadKept.Octets(HeadOctets(buffers))
    }

    private var tracking: CallMeter = CallMeter.Off

    /** What names this attempt to the call's followers. */
    private var stamp = 0

    /** Whether a redirect status is the call's answer, or only leads to it. */
    private var redirects: Redirects = Redirects.Off

    /** The next attempts are of a call with these: where its 2xx goes, who follows its bytes, and whether a redirect is its answer. */
    fun serve(
        delivery: Delivery,
        tracking: CallMeter,
        redirects: Redirects,
    ) {
        this.delivery = delivery
        this.tracking = tracking
        this.redirects = redirects
    }

    // ── written by the lane, read by the caller once resumed ─────────────────────────────────────────────────────

    /**
     * What the pool's end left of this attempt, in [RequestUnfinished]'s words, when the end cut it before any response head came:
     * written on the lane, read once the connection's pump is over. Null when nothing is owed.
     */
    var owes = false
        private set
    private var owedHead = false
    private var owedContent = 0L

    /** What [owes] says is owed, in [RequestUnfinished]'s words. Only when [owes]. */
    fun owedRequest(): RequestUnfinished =
        if (owedHead) RequestUnfinished.SentNoAck(call, BodySent.Counted(owedContent.bytes)) else RequestUnfinished.NotSent(call)

    /** How far the attempt came: [O_NONE], [O_NOT_PROCESSED], [O_ENDED] or [O_ANSWERED]. */
    var outcome = O_NONE
        private set
    var end: Failure = End.WeFinished
        private set
    var status = 0
        private set
    var keepAlive = Pool.NO_KEEP_ALIVE
        private set
    var hint: RetryHint = RetryHint.Unstated
        private set
    var received = 0L
        private set

    /** The version the answer came in. */
    var version: HttpVersion = HttpVersion.Http11
        private set

    /** Whether any byte of a response came: of an interim head, or of half a head, too. */
    var heard = false
        private set

    /** Request content bytes the connection took of this attempt. */
    var contentTaken = 0L
        private set

    /** Why this side ended the attempt: its content is not as its head declares it, or its response never came to a final head. */
    var fault: Fault = Fault.None
        private set
    private var interims = 0
    var tooLarge = 0
        private set

    /**
     * Where the content goes, once a 2xx head arrived whose content goes somewhere as it comes; [Delivery.Decoded] before that, and for
     * every other answer. The caller was resumed then.
     */
    var begun: Delivery = Delivery.Decoded
        private set

    private var offered = OFFER_NONE
    private var pieces = 0

    /** How far the request is: [Sending.Ended] once nothing more of it goes out. */
    private var request: Sending = Sending.Idle

    // The one piece of a content in one piece, held by its raw handle while [holding]: the caller reads it in place.
    private var held = 0L
    private var holding = false
    private var assembled: PlatformBuffer = buffers.allocate(0.bytes)

    // ── silence: the call's wait for progress; see [Silence] ───────────────────────────────────────────────────────

    /** The limit of the next attempts in nanoseconds; 0 when the call has none. Set by the caller before [begin]. */
    var silenceNs = 0L

    /** What the attempt waits for. */
    private val waiting = AtomicReference<Wait>(Wait.Nothing)

    /** The server's time ([serversTime]) at the last byte of this attempt that moved, or at the start of the wait. */
    private val moved = AtomicLong(0)

    /** Whose turn it is in a content that a block reads. */
    private val block = BlockTurns(pool.silence, this)

    /**
     * The attempt's [Turn] and [V_OPEN], or how the silence ended it, or [V_DONE] when the attempt ended first: one winner. With the turn in
     * it, a look at one attempt never ends the next, however late the look is.
     */
    private val verdict = AtomicLong(V_DONE)
    private val slot = AtomicInt(-1)

    /** What the wait for the head is called when it goes silent. Written before [waiting] says [Wait.Head], read after. */
    private var headWait: SilentWait = SilentWait.Head

    /** Whether the client's silence limit, not the peer or a link, ended this attempt. */
    val isSilent: Boolean get() = verdict.load() and V_STATE >= V_SILENT

    /** Starts watching the attempt in [wait] (only when the call has a limit). */
    private fun watching(wait: Wait) {
        val watch = pool.silence
        if (silenceNs == 0L) return
        val before = waiting.exchange(wait)
        if (before === wait) return
        if (slot.load() < 0) slot.store(watch.add(this))
        if (wait === Wait.App) return
        val now = watch.now()
        moved.store(serversTime(now))
        watch.arm(now.afterNanos(silenceNs))
    }

    /** The wait for content, once a head came: of the block that reads it, or of nobody but this. */
    private fun contentWait(): Wait = if (begun is Delivery.ToBlock) Wait.BlocksRead else Wait.Content

    private fun progress() {
        if (silenceNs == 0L) return
        moved.store(serversTime(pool.silence.now()))
    }

    private fun unwatch() {
        val at = slot.exchange(-1)
        if (at < 0) return
        waiting.store(Wait.Nothing)
        pool.silence.remove(this, at)
    }

    /** The watch's look at this attempt at [now]: when it falls due next, or [SilenceWatch.NEVER]; an attempt past its limit is ended here. */
    fun silenceDue(now: Long): Long {
        val open = verdict.load()
        if (open and V_STATE != V_OPEN) return SilenceWatch.NEVER
        // Every wait says here whether a clock runs in it: the watch looks at all calls each time one of them falls due.
        return when (waiting.load()) {
            Wait.Nothing -> SilenceWatch.NEVER
            Wait.App -> {
                // The writer gave pieces the connection has not taken: it is the server that does not take them, from when they were given.
                val flow = content
                val given = if (flow is RequestContent.Written && flow.outflow.isLentOut) flow.outflow.pendingSince.load() else 0L
                // Nothing given yet: no clock runs; looked at again a limit from now, for the piece that may be given before then.
                if (given == 0L) now.afterNanos(silenceNs) else cutIfDue(open, now, given, V_SILENT_UPLOAD)
            }
            Wait.Stream -> endIfNoStreamComes(now)
            Wait.Upload -> cutIfDue(open, now, 0L, V_SILENT_UPLOAD)
            Wait.Head, Wait.Content -> cutIfDue(open, now, 0L, V_SILENT)
            Wait.BlocksRead -> {
                // In this order: a piece found taken was said to be taken before that. One that is there has a reader on its way to it.
                if (!holdsPieces() && block.isServers) return cutIfDue(open, now, block.asked, V_SILENT)
                // No clock runs until a read waits, which arms the watch itself.
                pool.pause(Pool.AT_SILENCE_READING)
                SilenceWatch.NEVER
            }
        }
    }

    /** The attempt has no stream yet: [Wait.Stream]. Not the watch's verdict but the wait's own, which the stream may still win. */
    private fun endIfNoStreamComes(now: Long): Long {
        val at = placement
        if (at.othersRun()) return now.afterNanos(silenceNs)
        val left = leftAt(now, at.othersRanUntil())
        if (left > 0) return lookAgain(now, left)
        at.noStreamCame()
        return SilenceWatch.NEVER
    }

    /** The time of the server the attempt is on, less what the app's unread answers took of it. */
    override fun serversTime(now: Long): Long = placement.serversTime(now)

    /** No byte of the call moved since. */
    override fun since(asked: Long): Long = maxOf(moved.load(), asked)

    private fun holdsPieces(): Boolean = begun.let { it is Delivery.ToBlock && it.content.holdsPieces() }

    /**
     * Ends the attempt whose verdict was [open], as [silent], when it was the server's turn for the limit ([since]), of whom something was
     * [asked]; else when that falls due.
     */
    private fun cutIfDue(
        open: Long,
        now: Long,
        asked: Long,
        silent: Long,
    ): Long {
        val left = leftAt(now, asked)
        if (left > 0) return lookAgain(now, left)
        pool.pause(Pool.BEFORE_SILENCE_CUT)
        // A byte that came while this looked wins: the call goes on.
        val latest = leftAt(now, asked)
        if (latest > 0) return lookAgain(now, latest)
        // Read before the end is taken: once it is, the attempt may be over and this may be the next one's.
        val at = placement
        val under = lease
        // Its connection is about to have it: there is nothing to end yet.
        if (at === NotPlaced) return now.afterNanos(silenceNs)
        pool.pause(Pool.AT_SILENCE_VERDICT)
        if (verdict.compareAndSet(open, open or silent)) at.cut(under)
        return SilenceWatch.NEVER
    }

    /** How much of the limit is left at [now] of a wait that was [asked]. */
    private fun leftAt(
        now: Long,
        asked: Long,
    ): Long = since(asked).afterNanos(silenceNs) - serversTime(now)

    /** With [left] of the limit left: then, or a whole limit later while the server's time stands still, since nothing tells when it goes on. */
    private fun lookAgain(
        now: Long,
        left: Long,
    ): Long = now.afterNanos(if (placement.givesRoom()) left else silenceNs)

    private val cancelled: CompletionHandler = { cancelledIn(this) }

    // ── the caller ───────────────────────────────────────────────────────────────────────────────────────────────

    /** Whether the next attempt may use it: the lane is done with the last one, and nobody left it. */
    val isReusable: Boolean get() = handover.isDone

    /** The request of the next attempts: [head], whose [coding] it says, and its content, which no other reception reads. */
    fun carry(
        head: RequestHead,
        content: RequestContent,
        wanted: HeadWanted,
        coding: CodingAsked,
    ) {
        this.wanted = wanted
        this.coding = coding
        this.head = head
        this.content = content
    }

    /** The next attempt of call number [call], on a connection lent under [lease]. */
    fun begin(
        call: Long,
        lease: Long,
    ): Turn {
        releaseContent()
        this.call = call
        owes = false
        placement = NotPlaced
        this.lease = lease
        val sends = content
        if (sends is RequestContent.Whole) sends.rewind()
        outcome = O_NONE
        kept = HeadKept.None
        packing = Packing.None
        most = maxContent
        end = End.WeFinished
        offered = OFFER_NONE
        status = 0
        keepAlive = Pool.NO_KEEP_ALIVE
        hint = RetryHint.Unstated
        received = 0
        contentTaken = 0
        heard = false
        fault = Fault.None
        headWait = SilentWait.Head
        interims = 0
        tooLarge = 0
        begun = Delivery.Decoded
        waiter.store(Unasked)
        unwatch()
        turn = handover.begin()
        verdict.store(turn.number shl V_BITS or V_OPEN)
        stamp = tracking.stamp()
        request = if (hasContent) Sending.Content else Sending.Ended
        return turn
    }

    /** The connection took the attempt: [placement] reaches it, in its place [seq]. */
    fun placed(
        placement: Placement,
        seq: Seq,
    ) {
        this.placement = placement
        this.seq = seq
        // Its stamps are in the time of the server it is on.
        progress()
        if (silenceNs != 0L && placement.needsStream()) watching(Wait.Stream)
        val flow = content
        if (flow is RequestContent.Written) flow.outflow.carriedBy(placement, lease)
    }

    /** The connection has no place for it any more: nothing was sent. */
    fun notPlaced() {
        unwatch()
        outcome = O_NOT_PROCESSED
        handover.finish(turn).let { }
    }

    /** Waits for the attempt: [cont] is resumed by the lane, or here when it ended before anyone waited. */
    fun submit(cont: CancellableContinuation<Unit>) {
        // First of all: a caller that is cancelled already leaves the attempt too, also one that ended before anyone waited.
        cont.invokeOnCancellation(cancelled)
        if (!waiter.compareAndSet(Unasked, cont)) return cont.resume(Unit)
        // One that is gone is told its end, or was left by this caller.
        placement.submit(seq)
    }

    /**
     * The caller leaves the attempt: its place is abandoned and its connection ended. Any thread, however often: a
     * reception left is never reused, so this names the same attempt whenever it runs.
     */
    fun leave() {
        unwatch()
        val takes = handover.leave(turn)
        placement.left(seq, lease)
        // Released here only once the lane handed it over; before that, the lane releases it.
        if (takes) giveBack()
    }

    /** The request fields its caller, about to [leave] or [discard] it, gives it: they go with this reception's own memory. */
    fun owns(fields: Fields) {
        if (fields is FieldList) owned = owned + fields
    }

    /** As [owns], the request's content. */
    fun owns(content: RequestContent.Whole) {
        ownedContent = content
    }

    /** Whether its caller left it: nothing more is to be done for it. */
    val isLeft: Boolean get() = handover.isLeft(turn)

    /** The caller has no more use for it: its memory goes back now, or, while the lane still has the attempt, when the lane is done. */
    fun discard() {
        unwatch()
        if (handover.leave(turn)) giveBack()
    }

    /** By whoever the hand-over left it to, once. */
    private fun giveBack() {
        releaseContent()
        assembled.freeIfNeeded()
        again.leave()
        for (fields in owned) fields.release()
        owned = emptyList()
        ownedContent.release()
    }

    /** Ends the attempt's connection, or its stream, though its caller stayed to the end: what was left of its content is not wanted any more. */
    fun cut() = placement.cut(lease)

    /** The content received whole, [received] bytes: valid until [releaseContent]. */
    fun contentView(): ReadBuffer =
        when (pieces) {
            0 -> ReadBuffer.EMPTY_BUFFER
            1 -> if (holding) byteSegmentsOf(held).onlyRun() else assembledView()
            else -> assembledView()
        }

    private fun assembledView(): ReadBuffer {
        assembled.position(0)
        assembled.setLimit(received.toInt())
        return assembled
    }

    /** Releases the content: by whoever the hand-over made it the content of. */
    fun releaseContent() {
        releaseHeld()
        pieces = 0
        if (assembled.capacity > 0) {
            assembled.position(0)
            assembled.setLimit(assembled.capacity)
        }
    }

    /** Between calls: nothing of the last one's is kept alive. Only when [isReusable]. */
    fun rest() {
        placement = NotPlaced
        delivery = Delivery.Decoded
        begun = Delivery.Decoded
        tracking = CallMeter.Off
        redirects = Redirects.Off
        content = RequestContent.None
    }

    // ── the lane ─────────────────────────────────────────────────────────────────────────────────────────────────

    /**
     * [turn]'s request has its stream, in HTTP/1.1 its connection: the one place where the clock of its silence begins, whatever the version.
     * Until then no server was asked anything; the pool's limit, the dial's and the app's own bound that wait.
     */
    fun started(turn: Turn) {
        if (!admits(turn)) return
        tracking.started(stamp, hasContent)
        if (silenceNs != 0L) watching(if (hasContent) Wait.Upload else Wait.Head)
    }

    /** A response head of [turn]. */
    fun head(
        turn: Turn,
        response: ReceivedHead,
    ) {
        if (!admits(turn)) return
        heard = true
        progress()
        val code = response.status.code
        if (code < 200) {
            // A server that only ever says "wait" would hold the call for good.
            if (++interims > MAX_INTERIMS) {
                fault = Fault.Is(TooManyInterimHeads(MAX_INTERIMS))
                placement.cut(lease)
            }
            return
        }
        status = code
        version = response.version
        packing = packingOf(response.fields, coding, head.method, code)
        if (packing !== Packing.None) most = mostPacked(maxContent)
        // The content is what is waited for now, unless the request is still going out: its own waits end first.
        if (waiting.load() === Wait.Head) watching(Wait.Content)
        if (tracking !== CallMeter.Off && isAnswer(code)) declaredLength(response.fields) { tracking.downloads(it) }
        tracking.head(stamp, stopsRequestContent(code))
        val flow = content
        // The server said no: its writer's next write fails, and the answer is read on (RFC 9112 section 9.5, RFC 9113 section 8.1).
        if (flow is RequestContent.Written && stopsRequestContent(code)) flow.outflow.over(End.WeReset(noError()))
        if (wanted === HeadWanted.Always || Status(code).statusClass != StatusClass.Successful) {
            kept = HeadKept.Of(copied(response.fields))
        } else if (wanted === HeadWanted.IfCut) {
            // Kept as octets in this reception's own memory: only a content cut short, or a block, makes fields of them.
            again.keep(response.fields)
            kept = again
        }
        keepAlive = keepAliveTimeout(response.fields)
        if (response.status.asksLater) hint = response.fields.retryAfter()
        val to = delivery
        if (to === Delivery.Decoded || Status(code).statusClass != StatusClass.Successful) return
        // A caller that left before its head streams nothing: its pieces are released as they come.
        if (!handover.stream(turn)) return
        begun = to
        if (to is Delivery.ToBlock) {
            to.content.begins(packing)
            to.content.tells(if (silenceNs != 0L) block.also { it.begin(silenceNs) } else ReadTurns.Untold)
            if (waiting.load() === Wait.Content) watching(Wait.BlocksRead)
        }
        // The caller takes the content from here, as it comes.
        if (to is Delivery.ToBlock) declaredLength(response.fields) { to.content.expects(it) }
        waiter.exchange(Answered).resume(Unit)
    }

    /** A piece of [turn]'s content. */
    fun piece(
        turn: Turn,
        content: ByteSegments,
    ) {
        if (!admits(turn)) return content.close()
        progress()
        val n = content.size.inWholeBytes.toInt()
        if (isAnswer(status)) tracking.received(n.toLong())
        when (val to = begun) {
            Delivery.Decoded -> Unit
            is Delivery.ToBlock -> {
                received += n
                return to.content.deliver(content)
            }
        }
        if (tooLarge != 0) return content.close()
        if (!isAnswer(status) && received + n > REDIRECT_BOUND) {
            // The text of a redirect that is followed: more of it is not worth reading to keep the connection.
            tooLarge = 1
            content.close()
            return placement.cut(lease)
        }
        if (received + n > most) {
            tooLarge = 1
            // What came so far is the evidence, of an error body as of a success that is too large.
            content.close()
            // The rest may never end: the call has all it takes.
            return placement.cut(lease)
        }
        received += n
        when (pieces) {
            0 -> {
                pool.pause(Pool.BEFORE_HOLD)
                if (content.runCountOf() == 1) {
                    held = handleOf(content)
                    holding = true
                } else {
                    ensureAssembled(received.toInt())
                    content.forEachRunInPlace { assembled.write(it) }
                    content.close()
                }
            }
            else -> {
                ensureAssembled(received.toInt())
                if (holding) {
                    assembled.write(byteSegmentsOf(held).onlyRun())
                    releaseHeld()
                }
                content.forEachRunInPlace { assembled.write(it) }
                content.close()
            }
        }
        pieces++
        // It left as the piece was stored: the lane releases what it holds.
        if (handover.admit(turn) == Admission.Left) releaseContent()
    }

    /** What is ready of [turn]'s request content. */
    fun writeContent(
        turn: Turn,
        out: ContentOutlet,
    ) {
        if (!admits(turn)) return
        val flow = content
        if (flow is RequestContent.Written) return stream(flow.outflow, out)
        if (flow !is RequestContent.Whole) return
        if (offered == OFFER_NONE) {
            // The caller's content is borrowed and the connection may still hold the piece after the call returns (a
            // response can come before the request content has left): it goes as an owned copy in this line's memory.
            val owned = buffers.ownedCopy(flow.bytes)
            if (out.piece(owned) != Put.Taken) {
                owned.close()
                return
            }
            offered = OFFER_PIECE
            took(flow.bytes.remaining().toLong())
        }
        if (offered == OFFER_PIECE && out.finish(Fields.Empty) == Put.Taken) {
            offered = OFFER_DONE
        }
    }

    /** Lane only: whether the connection took the last byte of the request's content. Its end adds none when the size was declared. */
    fun sending(): Sending {
        val flow = content
        val isEnded = if (flow is RequestContent.Written) flow.outflow.isFinished || isAllOf(flow.outflow.total) else offered == OFFER_DONE
        return if (isEnded) Sending.Ended else Sending.Content
    }

    private fun isAllOf(total: TransferTotal): Boolean = total is TransferTotal.Known && total.bytes.inWholeBytes == contentTaken

    /** The link took more of [turn]'s request, or brought more of its response: the only two ways an attempt moves. */
    fun moved(turn: Turn) {
        if (admits(turn)) progress()
    }

    /** The link took the last byte of [turn]'s request: the head, or for a head that came already the content, is what is waited for. */
    fun requestLeft(turn: Turn) {
        if (!admits(turn)) return
        request = Sending.Ended
        tracking.requestLeft(stamp)
        if (silenceNs != 0L) watching(if (status != 0) contentWait() else Wait.Head)
    }

    /** The peer took no more of [turn]'s content, with [code]: its answer is waited for from now on, whatever the application still has to give. */
    fun requestStopped(
        turn: Turn,
        code: EndCode,
    ) {
        if (!admits(turn)) return
        headWait = SilentWait.HeadAfterStop(code)
        requestLeft(turn)
    }

    // The connection took them over. That is no progress: they wait in its own queue for the link ([moved]).
    private fun took(bytes: Long) {
        contentTaken += bytes
        tracking.sent(bytes)
    }

    /** What the writer of a streamed request lent; content that is not the length its head declares ends the attempt. */
    private fun stream(
        flow: Outflow,
        out: ContentOutlet,
    ) {
        try {
            flow.writeTo(out, ::took)
            // Once its last byte is out, what the application still does with its writer keeps no server waiting.
            if (silenceNs != 0L && request !== Sending.Ended) {
                when {
                    flow.isFinished -> watching(Wait.Upload)
                    // The end is taken, not gone: [requestLeft] says when it is.
                    // The connection has no room: it is the server that does not take it. Otherwise the application has not given the next piece.
                    flow.isHeld -> watching(Wait.Upload)
                    else -> watching(Wait.App)
                }
            }
        } catch (e: ContentLengthMismatch) {
            fault = Fault.Is(lengthFailure(e))
            flow.over(End.WeReset(EndCode.None))
            placement.cut(lease)
        }
    }

    /** The trailing fields of [turn]'s response, before its end. */
    fun trailers(
        turn: Turn,
        trailers: Fields,
    ) {
        val to = begun
        progress()
        if (to is Delivery.ToBlock && handover.admit(turn) == Admission.Open) to.content.trailers(trailers)
    }

    /** "No error" as the answer's version says it: HTTP/1.1 has no code to say it with. */
    private fun noError(): EndCode = if (version == HttpVersion.Http2) H2Code.NoError else EndCode.None

    private fun isAnswer(code: Int): Boolean = redirects === Redirects.Off || !leadsOn(code)

    /**
     * The pool is ending and [turn]'s attempt was cut by that before any head came: it owes the server [headSent] and
     * [contentSent] bytes, as [RequestUnfinished.NotSent] or [RequestUnfinished.SentNoAck]. An attempt its caller left is not the end's.
     */
    fun cutByEnd(
        turn: Turn,
        headSent: Boolean,
        contentSent: Long,
    ) {
        if (!pool.isClosed || !admits(turn)) return
        // An answer that came proves the head arrived, and no more: while the request's content was still going out, and the server had not told it to
        // stop (its 413 did), the request is owed just the same.
        if (status != 0 && (request === Sending.Ended || stopsRequestContent(status))) return
        owes = true
        owedHead = headSent
        owedContent = contentSent
    }

    /** Some of a response to [turn] came that was never a head. */
    fun heardSomething(turn: Turn) {
        if (admits(turn)) {
            heard = true
            progress()
        }
    }

    /** How [turn] came out, before [finish] hands it over. */
    fun settle(
        turn: Turn,
        outcome: Int,
        end: Failure,
    ) {
        if (!admits(turn)) return
        this.outcome = outcome
        // One winner: the end came before the watch looked, or the watch ended the attempt first and its end is what this was.
        this.end = if (settled(turn) == V_DONE) end else silentEnd(end)
        unwatch()
        val end = this.end
        if (outcome == O_NOT_PROCESSED || end !is End) return
        val flow = content
        // A whole answer to a request still being written: the server takes no more of it, and no write failed.
        if (flow is RequestContent.Written) flow.outflow.over(if (end === End.PeerFinished) End.PeerReset(noError()) else end)
        // A block reads it: nothing is sent again after it. Any other answer may be followed by another attempt, and the call says its end.
        if (begun is Delivery.ToBlock) tracking.over(end)
    }

    /**
     * The lane is done with [turn]: the caller to resume, last, or [Answered] when it left or was resumed. Its content is
     * the caller's from here, or, when it left, released now.
     */
    fun finish(turn: Turn): Continuation<Unit> {
        unwatch()
        when (handover.finish(turn)) {
            Admission.Open -> return waiter.exchange(Answered)
            Admission.Left -> {
                giveBack()
                // What the connection held of the writer's bytes goes back: a writer cancelled in a write waits for that.
                val flow = content
                if (flow is RequestContent.Written) flow.outflow.over(End.WeReset(EndCode.None))
            }
            Admission.Late -> pool.refuseLate()
        }
        return Answered
    }

    /**
     * Lane, or the thread of the caller that left: the connection's place for [turn] is over. When its caller left and nothing finished
     * the turn (no link ran it, so no end of it is told), what it held is released now; any other turn is as it was.
     */
    fun placeOver(turn: Turn) {
        if (handover.admit(turn) == Admission.Left) finish(turn).let { }
    }

    /** [V_DONE], or how the silence ended [turn] before this could. */
    private fun settled(turn: Turn): Long {
        val open = turn.number shl V_BITS or V_OPEN
        return if (verdict.compareAndSet(open, open or V_DONE)) V_DONE else verdict.load() and V_STATE
    }

    /** What an attempt that the silence ended comes to: an answer that had begun is cut in its content, whatever of the request was still to go. */
    private fun silentEnd(end: Failure): Failure {
        if (status != 0) return if (fault === Fault.None) End.Lost(LossKind.CallSilent) else end
        if (fault === Fault.None) {
            val wait = if (verdict.load() and V_STATE == V_SILENT_UPLOAD) SilentWait.Upload else headWait
            fault = Fault.Is(Silent(wait, silenceNs.nanoseconds))
        }
        return end
    }

    private fun silentInContent(): Boolean = isSilent && fault === Fault.None

    /** [turn]'s content is over with [end], for the block that had begun to read it ([begun], read before [finish] let the caller go). */
    fun endDelivery(
        begun: Delivery,
        end: End,
    ) {
        if (begun is Delivery.ToBlock) begun.content.ended(if (silentInContent()) End.Lost(LossKind.CallSilent) else end)
    }

    private fun admits(turn: Turn): Boolean {
        val found = handover.admit(turn)
        if (found == Admission.Late) pool.refuseLate()
        return found == Admission.Open
    }

    private fun releaseHeld() {
        if (holding) {
            holding = false
            byteSegmentsOf(held).close()
        }
    }

    private fun ensureAssembled(size: Int) {
        val a = assembled
        if (a.capacity >= size) return
        val grown = buffers.allocate((maxOf(size, a.capacity * 2, MIN_ASSEMBLED)).bytes)
        if (a.capacity > 0) {
            a.setLimit(a.position())
            a.position(0)
            grown.write(a)
        }
        a.freeIfNeeded()
        assembled = grown
    }

    override fun toString(): String = "Reception($turn, outcome=$outcome, status=$status)"

    companion object {
        const val O_NONE = 0
        const val O_NOT_PROCESSED = 1
        const val O_ENDED = 2
        const val O_ANSWERED = 3

        /** How many interim heads (1xx) one response may have before its final one. */
        const val MAX_INTERIMS = 100

        /** The most content of a followed redirect that is read, so that its connection can be used again. */
        private const val REDIRECT_BOUND = 16_384L

        // How an attempt ended, in the low bits of its verdict; the silent ones last.
        private const val V_BITS = 2
        private const val V_STATE = 3L
        private const val V_OPEN = 0L
        private const val V_DONE = 1L
        private const val V_SILENT = 2L
        private const val V_SILENT_UPLOAD = 3L

        private const val OFFER_NONE = 0
        private const val OFFER_PIECE = 1
        private const val OFFER_DONE = 2
        private const val MIN_ASSEMBLED = 4096
    }
}

/** No request yet. */
internal val NoHead = RequestHead(Method.Get, RequestTarget.Root, HttpVersion.Http11, Fields.Empty)

/** Nobody waits for the attempt yet. */
internal object Unasked : Continuation<Unit> {
    override val context: CoroutineContext get() = EmptyCoroutineContext

    override fun resumeWith(result: Result<Unit>) = Unit
}

/** Whoever waited for the attempt was resumed, or is about to be. */
internal object Answered : Continuation<Unit> {
    override val context: CoroutineContext get() = EmptyCoroutineContext

    override fun resumeWith(result: Result<Unit>) = Unit
}

/** Whether this side had a reason of its own to end an attempt. */
internal sealed interface Fault {
    object None : Fault

    class Is(
        val why: Failure,
    ) : Fault
}

/** Whether a client that follows redirects goes on from an answer of [code] (RFC 9110 section 15.4). */
internal fun leadsOn(code: Int): Boolean = code == 301 || code == 302 || code == 303 || code == 307 || code == 308

/** The length [fields] declare, when they declare one. */
private inline fun declaredLength(
    fields: Fields,
    known: (ByteCount) -> Unit,
) {
    var bound = BodyBound.None
    for (i in 0 until fields.size) {
        if (fields.nameIs(i, FieldNames.ContentLength)) bound = fields.valueBytes(i) { b, from, to -> bound.declare(b, from, to) }
    }
    bound.fold(none = { }, exactly = { known(it.bytes) }, invalid = { })
}

/** Which answers keep the fields of their head: a failure's always; a success's only when the call asked. */
internal sealed interface HeadWanted {
    /** A success's too, in memory its next attempt uses again: for a content that is cut short. */
    object IfCut : HeadWanted

    object OnFailure : HeadWanted

    object Always : HeadWanted
}

/** The fields of an answer's head, copied into managed memory so they outlive the connection's read buffer. */
internal sealed interface HeadKept {
    object None : HeadKept

    class Of(
        val fields: FieldList,
    ) : HeadKept

    /**
     * In memory the next attempt uses again. A block's coroutine may still copy them when its call is over: they are given back once the call
     * [leave]s them and nobody copies, by whichever is the last.
     */
    class Octets(
        private val octets: HeadOctets,
    ) : HeadKept {
        /** How many copy now, times [COPY], and [LEFT]. */
        private val word = AtomicInt(0)

        /** Before anybody was given these: only the lane has them. */
        fun keep(from: NamedFields) = octets.keep(from)

        fun copied(): FieldList {
            while (true) {
                val w = word.load()
                if (w and LEFT != 0) throw ResponseAfterBlock()
                if (word.compareAndSet(w, w + COPY)) break
            }
            try {
                return octets.fields(com.ditchoom.io.keptMemory())
            } finally {
                if (word.addAndFetch(-COPY) == LEFT) octets.release()
            }
        }

        /** The call has no more use for them. Once. */
        fun leave() {
            if (word.addAndFetch(LEFT) == LEFT) octets.release()
        }

        private companion object {
            const val LEFT = 1
            const val COPY = 2
        }
    }
}

/** The fields that were kept, for the caller of a content that came [packing]. */
@OptIn(com.ditchoom.io.InternalIoApi::class)
internal fun HeadKept.toFields(packing: Packing): FieldList =
    when (this) {
        is HeadKept.Of -> fields.describing(packing)
        is HeadKept.Octets -> copied().describing(packing)
        HeadKept.None -> FieldList(com.ditchoom.io.keptMemory())
    }

@OptIn(com.ditchoom.io.InternalIoApi::class)
private fun copied(from: com.ditchoom.sansio.Fields): FieldList {
    val list = FieldList(com.ditchoom.io.keptMemory())
    for (i in 0 until from.size) list.addBinary(from.name(i), from.value(i))
    return list
}

/** What an HTTP/1.1 exchange still has to send. */
internal sealed interface Sending {
    /** Nothing: a request without content, one whose last byte left, or no exchange. */
    object Idle : Sending

    /** Content its writer has not ended. */
    object Content : Sending

    /** Content the machine took to its end, some of it still on its way into the link. */
    object Ended : Sending
}
