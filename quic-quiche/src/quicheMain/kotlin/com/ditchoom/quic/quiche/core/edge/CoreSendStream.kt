@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(ExperimentalAtomicApi::class, InternalBufferApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.ChainedWriteBuffer
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.buffer.pool.segmentsRunSlice
import com.ditchoom.buffer.pool.segmentsRunTotal
import com.ditchoom.buffer.pool.segmentsRunWindow
import com.ditchoom.io.Deadline
import com.ditchoom.io.loop.Published
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TooLarge
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.outcome.TrySendFailed
import com.ditchoom.quic.AbortWhy
import com.ditchoom.quic.Gone
import com.ditchoom.quic.QuicAbortCodes
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicSendSeam
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicSends
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamPriority
import com.ditchoom.quic.StreamRoom
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A [SendHalf] as the public [QuicSendStream]: one mechanism, the stream's [SendOutbox], which sends pool memory in
 * place. A value is encoded into the outbox's own memory, and [write] copies a caller's bytes there, read in place
 * through a cursor of its own; the suspending calls loop with the [gate]'s waits. Every sending call holds the [gate]
 * from call to return, and answers SenderBusy at once while another holds it. Every outcome of a write is a value, and
 * a failure stays.
 */
@Published
internal class CoreSendStream(
    connection: CoreConnection,
    private val half: SendHalf,
    val codes: QuicAbortCodes,
) : QuicSends(),
    QuicSendStream {
    /** The connection's memory, where its packets are made. */
    override val memory: BufferFactory get() = outbox.bufferFactory

    override fun chain(): ChainedWriteBuffer = outbox.chain()

    override fun chainDone() = outbox.chainDone()

    override fun turnDue(): Boolean = outbox.sentInline.turnDue()

    override suspend fun giveTurn() = outbox.sentInline.giveTurn()

    /** The stream's send queue; its receive direction listens to it for room. */
    val outbox: SendOutbox = StreamOutbox(connection, half.id, SenderGate(connection.clocks))

    /** The stream's one sender: a sending call [SenderGate.claim]s it, and only that call queues and waits. */
    val gate: SenderGate get() = outbox.gate

    private val verdict = AtomicReference<Verdict>(Verdict.Writing)

    /** Where sending stands. */
    fun verdict(): Verdict = verdict.load()

    /** Whether [why] is the first failure, which stays; a reset of ours is not one. */
    fun failed(why: StreamWrite.NotWritten): Boolean {
        while (true) {
            val now = verdict.load()
            if (now is Verdict.Failed) return false
            if (verdict.compareAndSet(now, Verdict.Failed(why))) return true
        }
    }

    /** Whether a link took this direction: nothing was sent on it, and it was not ended. Every send after is told it is over. */
    fun takenByLink(): Boolean {
        if (gate.claim() == SenderClaim.Busy) return false
        try {
            if (!outbox.isOpen() || outbox.queuedEver() != 0L || !verdict.compareAndSet(Verdict.Writing, LINKED)) return false
            // The queue is over for its callers too, so none of its calls puts bytes or our FIN beside the link's.
            outbox.over(Gone.Finished)
            return true
        } finally {
            gate.release()
        }
    }

    override val id: QuicStreamId get() = half.id
    override val writePolicy: Deadline get() = half.writePolicy

    override val scopedSends: QuicSends get() = this

    /** Made once with the stream, so a write through it allocates nothing. */
    override val seam: QuicSendSeam = CoreSendSeam(this)

    /**
     * A run of segments the caller is about to close: native memory of [ADOPT_FROM_BYTES] or more is kept as it is (the stream's queue holds a reference to its
     * link, and sends from where it lies), so nothing is copied. A smaller run costs less to copy than the hold's three objects
     * (about 300 B a send, measured), so it joins the queue's chunk as a copy does; so does a run the queue cannot take whole now, or memory quiche cannot
     * read: queued as [sendNow] does, and copied.
     */
    override fun sendRunNow(
        segments: ByteSegments,
        run: Int,
        bytes: ReadBuffer,
        policy: Deadline,
    ): Any {
        if (bytes.remaining() >= ADOPT_FROM_BYTES && adopted(segments, run, bytes)) {
            bytes.position(bytes.limit())
            return Unit
        }
        return sendNow(bytes, SendEnd.More)
    }

    /**
     * The runs of one message, as the sender from the first to the last: no other call's bytes, and no FIN, come between them. A caller that
     * leaves with a part queued has the rest queued on its way out, as a write of one buffer does ([awaitRoomOrFinish]); a deadline
     * ([CallEnd]) resets the direction when it passes with a part queued ([passed]).
     */
    override suspend fun sendRunsWaiting(
        now: Any,
        segments: ByteSegments,
        policy: Deadline,
    ): Any {
        val until = CallEnd.of(policy, gate.clocks)
        if (!gate.awaitTurn(until)) return DEADLINE_PASSED
        val handle = handleOf(segments)
        val runs = segmentsRunTotal(handle)
        val start = outbox.queuedEver()
        var run = 0
        var answered = false
        try {
            while (run < runs) {
                val bytes = segmentsRunWindow(handle, run, 0)
                if (!adoptedInTurn(segments, run, bytes)) {
                    val written = queued(bytes, bytes.position() - taken(start), start, WriteEnd.More, until)
                    if (written is StreamWrite.NotWritten) {
                        answered = true
                        return failureOf(written)
                    }
                }
                run++
            }
            answered = true
            return valueSettled()
        } finally {
            // Its caller left with a part out: the rest still goes. The run it stopped in is queued by now.
            if (!answered && taken(start) > 0) {
                while (++run < runs) segmentsRunWindow(handle, run, 0).let { outbox.queueRest(it, it.position(), WriteEnd.More) }
            }
            gate.release()
        }
    }

    private fun adoptedInTurn(
        segments: ByteSegments,
        run: Int,
        bytes: ReadBuffer,
    ): Boolean {
        val length = bytes.remaining()
        if (length < ADOPT_FROM_BYTES || bytes.nativeMemoryAccess == null || verdict.load() is Verdict.Failed) return false
        val start = bytes.position()
        val end = bytes.limit()
        // The slice holds the run's memory out of its pool and answers the run's own native address and size.
        val kept = segmentsRunSlice(handleOf(segments), run, 0, length)
        if (outbox.adopt(kept) === Queued.All) return true
        kept.freeIfNeeded()
        // The run's own bounds again, for the copy that follows.
        bytes.setLimit(end)
        bytes.position(start)
        return false
    }

    /** Whether the stream's queue took run [run] of [segments], viewed by [bytes], without a copy. */
    private fun adopted(
        segments: ByteSegments,
        run: Int,
        bytes: ReadBuffer,
    ): Boolean {
        if (!bytes.hasRemaining() || gate.claim() == SenderClaim.Busy) return false
        return outbox.sendingNow({ kept -> kept && outbox.settled(Queued.All, WriteEnd.More) === Queued.All }) {
            adoptedInTurn(segments, run, bytes)
        }
    }

    /** Queues [bytes] from their position, as [write] does, and moves them past what it took; one that must wait goes on holding the [gate]. */
    override fun sendNow(
        bytes: ReadBuffer,
        end: SendEnd,
    ): Any {
        if (gate.claim() == SenderClaim.Busy) return Waits.Turn
        when (val now = verdict.load()) {
            is Verdict.Failed -> {
                gate.release()
                return failureOf(now.why)
            }
            is Verdict.Writing, is Verdict.Reset -> Unit
        }
        val start = outbox.queuedEver()
        when (end) {
            SendEnd.More -> {
                var owed = false
                outbox.deferHandOff()
                val tried =
                    gate.firstTry({ it === Queued.Part }) {
                        try {
                            outbox.queue(bytes, bytes.position(), WriteEnd.More)
                        } finally {
                            owed = outbox.endDeferral()
                        }
                    }
                if (owed) outbox.handOff()
                when (val sent = if (tried === Queued.All) outbox.settled(tried, WriteEnd.More) else tried) {
                    is Queued.All -> {
                        bytes.position(bytes.limit())
                        return Unit
                    }
                    is Queued.Ended -> return failureOf(sent.why())
                    is Queued.Part -> Unit
                }
            }
            SendEnd.Finish -> return Waits.HeldWhole
        }
        return Waits.Held(start)
    }

    // No frame of its own: every path ends in the call that waits.
    override suspend fun sendWaiting(
        now: Any,
        bytes: ReadBuffer,
        end: SendEnd,
        policy: Deadline,
    ): Any =
        when {
            now is Waits.Held -> sendHeld(bytes, now.start, end, CallEnd.of(policy, gate.clocks))
            now === Waits.HeldWhole -> sendHeld(bytes, outbox.queuedEver(), end, CallEnd.of(policy, gate.clocks))
            else -> sendInTurn(bytes, end, CallEnd.of(policy, gate.clocks))
        }

    private suspend fun sendInTurn(
        bytes: ReadBuffer,
        end: SendEnd,
        until: CallEnd,
    ): Any = if (gate.awaitTurn(until)) sendHeld(bytes, outbox.queuedEver(), end, until) else DEADLINE_PASSED

    /** As the sender, which it gives back: the rest of [bytes], for a send that began with the outbox's count at [start]. */
    private suspend fun sendHeld(
        bytes: ReadBuffer,
        start: Long,
        end: SendEnd,
        until: CallEnd,
    ): Any {
        val first = bytes.position()
        try {
            return when (val written = queued(bytes, first, start, end.writeEnd(), until)) {
                is StreamWrite.Written -> if (end == SendEnd.Finish) answer(finished(until)) else Unit
                is StreamWrite.NotWritten -> failureOf(written)
            }
        } finally {
            bytes.position(minOf(first + taken(start), bytes.limit()))
            gate.release()
        }
    }

    override fun <T> valueNow(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
    ): Any {
        if (end == SendEnd.Finish || gate.claim() == SenderClaim.Busy) return Waits.Turn
        return outbox.sendingNow({ sent -> if (sent === Unit) valueSettled() else sent }) {
            when (val now = verdict.load()) {
                is Verdict.Failed -> failureOf(now.why)
                is Verdict.Writing, is Verdict.Reset ->
                    when (val placed = outbox.place(value, encoder, WriteEnd.More)) {
                        is Queued.All -> Unit
                        is Queued.Part -> Waits.Turn
                        is Queued.Ended -> failureOf(placed.why())
                        is Placed.TooLarge -> tooLarge(placed.needed)
                    }
            }
        }
    }

    private fun valueSettled(): Any =
        when (val sent = outbox.settled(Queued.All, WriteEnd.More)) {
            is Queued.Ended -> failureOf(sent.why())
            is Queued.All, is Queued.Part -> Unit
        }

    override suspend fun <T> valueWaiting(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
        policy: Deadline,
    ): Any {
        val until = CallEnd.of(policy, gate.clocks)
        if (!gate.awaitTurn(until)) return DEADLINE_PASSED
        try {
            return answer(placed(value, encoder, end, until))
        } finally {
            gate.release()
        }
    }

    // Few locals across its waits: they are its frame, and a short stream pays for one.
    override suspend fun closeWrite(): Outcome<Unit, TransferFailed> {
        if (gate.claim() == SenderClaim.Busy && !gate.standInLine(Deadline.UntilClosed)) return Outcome.failed(DEADLINE_PASSED)
        try {
            val asked = endAsked()
            return ended(if (asked === StreamWrite.Written) finTaken(outbox.awaitFinTaken(writePolicy)) else asked)
        } finally {
            gate.release()
        }
    }

    override fun <T> trySend(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
    ): Outcome<Unit, TrySendFailed> = tried(end.writeEnd()) { outbox.place(value, encoder, end.writeEnd()) }

    override fun tryFinish(): Outcome<Unit, TrySendFailed> = tried(WriteEnd.Finish) { outbox.finishAsked() }

    override fun finishOwed() {
        outbox.finishOwed()
    }

    private inline fun tried(
        end: WriteEnd,
        place: () -> Placed,
    ): Outcome<Unit, TrySendFailed> {
        if (gate.claim() == SenderClaim.Busy) return Outcome.failed(SENDER_IN_USE)
        // The loop gets the feed after the sender is given back, so a reply it makes at once is not refused for this send.
        val placed = outbox.sendingNow({ if (it is Queued) outbox.settled(it, end) else it }, place)
        return when (placed) {
            is Queued.All -> Outcome.Ok
            is Queued.Part -> Outcome.failed(NO_ROOM)
            is Queued.Ended -> Outcome.failed(failureOf(placed.why()))
            is Placed.TooLarge -> Outcome.failed(tooLarge(placed.needed))
        }
    }

    override suspend fun awaitRoom(policy: Deadline): Outcome<Unit, TransferFailed> {
        val until = CallEnd.of(policy, gate.clocks)
        if (!gate.awaitTurn(until)) return Outcome.failed(DEADLINE_PASSED)
        try {
            return when (val room = outbox.awaitRoom(until.partQueued())) {
                is StreamRoom.Room -> Outcome.Ok
                is StreamRoom.DeadlinePassed -> Outcome.failed(DEADLINE_PASSED)
                is Gone.Over -> Outcome.failed(failureOf(room))
            }
        } finally {
            gate.release()
        }
    }

    /** A direction a link has is over for its callers: the link alone resets it. */
    override fun reset(code: QuicAppErrorCode) = reset(code, AbortWhy.AppAsked)

    fun reset(
        code: QuicAppErrorCode,
        why: AbortWhy,
    ) {
        if (!verdict.compareAndSet(Verdict.Writing, Verdict.Reset(End.WeReset(code))) && verdict.load() === LINKED) return
        outbox.resetHere()
        half.reset(code, why)
    }

    /** The loop answers: while it may be handing the queue's head to quiche, no other thread can tell. */
    fun whenNothingWent(then: () -> Unit) = half.connection.submit(NothingWentWork(outbox, then), CallerPlace.HandToLoop)

    override fun reprioritize(priority: StreamPriority) = half.reprioritize(priority)

    /**
     * The block that owned this stream was cancelled with this direction open: it is reset with [code] once what was
     * written is acknowledged, or at the write bound (owner answer 5). What is queued still goes first. A direction that
     * finished, or is finishing, keeps its FIN.
     */
    fun resetAfterAcked(code: QuicAppErrorCode) {
        if (plainState() != PlainState.Open) return
        verdict.compareAndSet(Verdict.Writing, Verdict.Reset(End.WeReset(code))).let { }
        half.resetAfterAcked(code, outbox.queuedEver()) { outbox.resetHere() }
    }

    /** The block that owned this stream returned: a direction still open is finished. */
    suspend fun complete() {
        if (plainState() == PlainState.Open) {
            val _ = closeWrite() // the block returned with nobody to tell: a finish that fails leaves the verdict the stream holds
        }
    }

    /** The direction's state now, read for a failure's report only. */
    internal fun report(): String =
        "stream $id send: verdict ${when (val now = verdict.load()) {
            is Verdict.Writing -> "writing"
            is Verdict.Reset -> "reset"
            is Verdict.Failed -> "failed ${now.why}"
        }}; ${outbox.report()}"

    /** Whether this direction is still open: not finished, reset or failed. One whose reset waits for what was written is reset, not open. */
    fun plainState(): PlainState = if (verdict.load() is Verdict.Writing && outbox.isOpen()) PlainState.Open else PlainState.Done

    /** Its block ended with this direction open: it is reset with [code]. One that is finished, or was asked to finish, keeps its FIN. */
    fun cut(code: QuicAppErrorCode = codes.writeCut) {
        if (plainState() == PlainState.Open) reset(code)
    }
}
