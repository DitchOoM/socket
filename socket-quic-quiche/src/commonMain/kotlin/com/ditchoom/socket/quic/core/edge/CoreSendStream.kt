@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TooLarge
import com.ditchoom.socket.quic.Gone
import com.ditchoom.socket.quic.NeverThis
import com.ditchoom.socket.quic.NotNow
import com.ditchoom.socket.quic.QuicAbortCodes
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.QuicCloseCircumstance
import com.ditchoom.socket.quic.QuicSendSeam
import com.ditchoom.socket.quic.QuicSendStream
import com.ditchoom.socket.quic.QuicSends
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.QuicStreamSide
import com.ditchoom.socket.quic.SendEnd
import com.ditchoom.socket.quic.StreamRoom
import com.ditchoom.socket.quic.StreamRoomWait
import com.ditchoom.socket.quic.StreamSend
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.quic.core.observe.Published
import com.ditchoom.socket.quic.core.stream.WriteEnd
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Where a caller's sending on a public stream stands: a failure that ended it is what every later call answers. */
private sealed interface Verdict {
    data object Writing : Verdict

    /** This side reset it with [end]'s code; a write still answers as the outbox does. */
    class Reset(
        val end: End.WeReset,
    ) : Verdict

    class Failed(
        val why: StreamWrite.NotWritten,
    ) : Verdict
}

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
    private val codes: QuicAbortCodes,
) : QuicSends(),
    QuicSendStream,
    QuicSendSeam {
    /** The stream's send queue; its receive direction listens to it for room. */
    val outbox: SendOutbox = StreamOutbox(connection, half.id, SenderGate())

    /** The stream's one sender: a sending call [SenderGate.claim]s it, and only that call queues and waits. */
    val gate: SenderGate get() = outbox.gate

    /** The seam's one answer for want of room, made by its first try; its wait takes the sender as a call of its own, or answers room at once. */
    private val full: NotNow.WindowFull
        get() {
            if (!::windowFull.isInitialized) {
                windowFull = NotNow.WindowFull(StreamRoomWait { policy -> gate.held({ StreamRoom.Room }) { outbox.awaitRoom(policy) } })
            }
            return windowFull
        }

    private lateinit var windowFull: NotNow.WindowFull

    private val verdict = AtomicReference<Verdict>(Verdict.Writing)

    override val id: QuicStreamId get() = half.id
    override val writePolicy: WritePolicy get() = half.writePolicy

    override val scopedSends: QuicSends get() = this

    override val seam: QuicSendSeam get() = this

    /** Queues [bytes] from their position, as [write] does, and moves them past what it took; one that must wait goes on holding the [gate]. */
    override fun sendNow(
        bytes: ReadBuffer,
        end: SendEnd,
    ): Any {
        if (gate.claimInLine() == SenderClaim.Busy) return Waits.Turn
        when (val now = verdict.load()) {
            is Verdict.Failed -> {
                gate.release()
                return failureOf(now.why)
            }
            is Verdict.Writing, is Verdict.Reset -> Unit
        }
        val start = outbox.queuedEver()
        when (end) {
            SendEnd.More ->
                when (val tried = gate.firstTry({ it === Queued.Part }) { outbox.queue(bytes, bytes.position(), WriteEnd.More) }) {
                    Queued.All -> {
                        bytes.position(bytes.limit())
                        return Unit
                    }
                    is Queued.Ended -> return failureOf(tried.why())
                    Queued.Part -> Unit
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
        policy: WritePolicy,
    ): Any =
        when (now) {
            is Waits.Held -> sendHeld(bytes, now.start, end, policy)
            is Waits.HeldWhole -> sendHeld(bytes, outbox.queuedEver(), end, policy)
            else -> sendInTurn(bytes, end, policy)
        }

    private suspend fun sendInTurn(
        bytes: ReadBuffer,
        end: SendEnd,
        policy: WritePolicy,
    ): Any = if (gate.awaitTurn(policy)) sendHeld(bytes, outbox.queuedEver(), end, policy) else DEADLINE_PASSED

    /** As the sender, which it gives back: the rest of [bytes], for a send that began with the outbox's count at [start]. */
    private suspend fun sendHeld(
        bytes: ReadBuffer,
        start: Long,
        end: SendEnd,
        policy: WritePolicy,
    ): Any {
        val first = bytes.position()
        try {
            return when (val written = queued(bytes, first, start, end.writeEnd(), policy)) {
                is StreamWrite.Written -> if (end == SendEnd.Finish) answer(finished(policy)) else Unit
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
        if (end == SendEnd.Finish || gate.claimInLine() == SenderClaim.Busy) return Waits.Turn
        try {
            return when (val now = verdict.load()) {
                is Verdict.Failed -> failureOf(now.why)
                is Verdict.Writing, is Verdict.Reset ->
                    when (val placed = outbox.place(value, encoder, WriteEnd.More)) {
                        is Queued.All -> Unit
                        is Queued.Part -> Waits.Turn
                        is Queued.Ended -> failureOf(placed.why())
                        is Placed.TooLarge -> tooLarge(placed.needed)
                    }
            }
        } finally {
            gate.release()
        }
    }

    override suspend fun <T> valueWaiting(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
        policy: WritePolicy,
    ): Any {
        if (!gate.awaitTurn(policy)) return DEADLINE_PASSED
        try {
            return answer(placed(value, encoder, end, policy))
        } finally {
            gate.release()
        }
    }

    // Few locals across its waits: they are its frame, and a short stream pays for one.
    override suspend fun finish(): Outcome<Unit> {
        if (gate.claimInLine() == SenderClaim.Busy && !gate.standInLine(WritePolicy.UntilClosed)) return Outcome.failed(DEADLINE_PASSED)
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
    ): Outcome<Unit> =
        tried { outbox.place(value, encoder, end.writeEnd()) }

    override fun tryFinish(): Outcome<Unit> = tried { outbox.finishAsked() }

    private inline fun tried(place: () -> Placed): Outcome<Unit> {
        if (gate.claimInLine() == SenderClaim.Busy) return Outcome.failed(SENDER_IN_USE)
        val placed =
            try {
                place()
            } finally {
                gate.release()
            }
        return when (placed) {
            is Queued.All -> Outcome.Ok
            is Queued.Part -> Outcome.failed(NO_ROOM)
            is Queued.Ended -> Outcome.failed(failureOf(placed.why()))
            is Placed.TooLarge -> Outcome.failed(tooLarge(placed.needed))
        }
    }

    override suspend fun awaitRoom(policy: WritePolicy): Outcome<Unit> {
        if (!gate.awaitTurn(policy)) return Outcome.failed(DEADLINE_PASSED)
        try {
            return when (val room = outbox.awaitRoom(policy)) {
                is StreamRoom.Room -> Outcome.Ok
                is StreamRoom.DeadlinePassed -> Outcome.failed(DEADLINE_PASSED)
                is Gone.Over -> Outcome.failed(failureOf(room))
            }
        } finally {
            gate.release()
        }
    }

    private fun ended(written: StreamWrite): Outcome<Unit> =
        when (written) {
            is StreamWrite.Written -> Outcome.Ok
            is StreamWrite.NotWritten -> Outcome.failed(failureOf(written))
        }

    /** [written] as the verbs' primitives answer it: [Unit], or the [Failure]. */
    private fun answer(written: StreamWrite): Any =
        when (written) {
            is StreamWrite.Written -> Unit
            is StreamWrite.NotWritten -> failureOf(written)
        }

    private fun failureOf(why: Gone.Over): Failure = failureOf(why as StreamWrite.NotWritten)

    private fun failureOf(why: StreamWrite.NotWritten): Failure =
        when (why) {
            is Gone.PeerStopped -> why.failure
            is Gone.ConnectionEnded -> why.failure
            is Gone.DeadlinePassed -> if (why.bytesTaken == 0L) DEADLINE_PASSED else DeadlinePassed(why.bytesTaken)
            is NotNow.SenderBusy -> SENDER_IN_USE
            is NeverThis.TooLarge -> TooLarge(why.neededBytes.toLong(), why.maxBytes.toLong())
            is Gone.Finished ->
                when (val now = verdict.load()) {
                    is Verdict.Reset -> now.end
                    is Verdict.Writing, is Verdict.Failed -> End.WeFinished
                }
        }

    private fun tooLarge(needed: Int) = TooLarge(needed.toLong(), VALUE_MAX_BYTES.toLong())

    override fun tryWriteEnd(): StreamSend = gate.held({ SENDER_BUSY }) { outbox.finishAsked().answer(full) }

    override fun <T> tryWriteValue(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
    ): StreamSend = gate.held({ SENDER_BUSY }) { outbox.place(value, encoder, end.writeEnd()).answer(full) }

    override suspend fun <T> writeValue(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
        policy: WritePolicy,
    ): StreamWrite =
        gate.held({ WRITE_BUSY }) {
            placed(value, encoder, end, policy)
        }

    /** As the sender: all of [value] queued, and our FIN taken when [end] asks for it; inline, so it runs in its caller's one frame. */
    private suspend inline fun <T> placed(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
        policy: WritePolicy,
    ): StreamWrite {
        when (val now = verdict.load()) {
            is Verdict.Failed -> return now.why
            is Verdict.Writing, is Verdict.Reset -> currentCoroutineContext().ensureActive()
        }
        return when (val sent = outbox.placeWaiting(value, encoder, end.writeEnd(), policy)) {
            is ValueWritten.Taken -> if (end == SendEnd.Finish) finished(policy) else StreamWrite.Written
            is ValueWritten.TooLarge -> NeverThis.TooLarge(sent.needed, VALUE_MAX_BYTES)
            is ValueWritten.DeadlinePassed -> cut(0)
            is ValueWritten.Over -> notWritten(sent.why, 0)
        }
    }

    /**
     * Takes the sender and queues [bytes] from their position, read in place: the cursor is the count of bytes the
     * outbox took, so [bytes] never move. A write without our FIN that the queue takes whole at once gives the sender
     * back here and never makes the waiting loop's frame. Otherwise the sender passes, held, to [queuedReleasing].
     */
    override suspend fun write(
        bytes: ReadBuffer,
        end: SendEnd,
        policy: WritePolicy,
    ): StreamWrite {
        if (gate.claim() == SenderClaim.Busy) return WRITE_BUSY
        when (val now = verdict.load()) {
            is Verdict.Failed -> {
                gate.release()
                return now.why
            }
            is Verdict.Writing, is Verdict.Reset -> Unit
        }
        val first = bytes.position()
        val start = outbox.queuedEver()
        when (end) {
            SendEnd.More ->
                if (gate.firstTry({ it !== Queued.All }) { outbox.queue(bytes, first, WriteEnd.More) } === Queued.All) {
                    return StreamWrite.Written
                }
            SendEnd.Finish -> Unit
        }
        return queuedReleasing(bytes, first, start, end, policy)
    }

    /** [queued], then our FIN taken when [end] asks for it, as the sender, which it gives back on its way out. */
    private suspend fun queuedReleasing(
        bytes: ReadBuffer,
        first: Int,
        start: Long,
        end: SendEnd,
        policy: WritePolicy,
    ): StreamWrite =
        try {
            when (val written = queued(bytes, first, start, end.writeEnd(), policy)) {
                is StreamWrite.Written ->
                    when (end) {
                        SendEnd.More -> written
                        SendEnd.Finish -> finished(policy)
                    }
                is StreamWrite.NotWritten -> written
            }
        } finally {
            gate.release()
        }

    /**
     * As the sender: queues all of [bytes] from their index [first], waiting for room as it must; with [WriteEnd.Finish]
     * our FIN goes in the step that queues their last. The outbox's count stood at [start] when the write began, so what
     * it counts since is how far the write got. Inline, so it runs in its caller's one frame.
     */
    private suspend inline fun queued(
        bytes: ReadBuffer,
        first: Int,
        start: Long,
        end: WriteEnd,
        policy: WritePolicy,
    ): StreamWrite {
        when (val now = verdict.load()) {
            is Verdict.Failed -> return now.why
            is Verdict.Writing, is Verdict.Reset -> Unit
        }
        while (true) {
            when (val sent = outbox.queue(bytes, first + taken(start), end)) {
                is Queued.All -> return StreamWrite.Written
                is Queued.Ended -> return over(sent.why(), taken(start))
                is Queued.Part ->
                    when (val room = outbox.awaitRoom(policy)) {
                        is StreamRoom.Room -> Unit
                        is StreamRoom.DeadlinePassed -> return cut(taken(start))
                        is Gone.Over -> return over(room, taken(start))
                    }
            }
        }
    }

    /** The bytes this sender's write queued since the outbox's count stood at [start]. */
    private fun taken(start: Long): Int = (outbox.queuedEver() - start).toInt()

    override suspend fun writeEnd(): StreamWrite =
        gate.held({ WRITE_BUSY }) {
            val asked = endAsked()
            if (asked === StreamWrite.Written) finTaken(outbox.awaitFinTaken(writePolicy)) else asked
        }

    /** As the sender: our FIN asked for, unless a failure ended the direction. */
    private fun endAsked(): StreamWrite =
        when (val now = verdict.load()) {
            is Verdict.Failed -> now.why
            is Verdict.Writing, is Verdict.Reset -> finAsked()
        }

    /** As the sender: asks for our FIN, if it was not asked for, and waits until quiche took it; inline, so it runs in its caller's one frame. */
    private suspend inline fun finished(policy: WritePolicy): StreamWrite {
        val asked = finAsked()
        return if (asked === StreamWrite.Written) finTaken(outbox.awaitFinTaken(policy)) else asked
    }

    private fun finAsked(): StreamWrite =
        when (val asked = outbox.finishAsked()) {
            is Queued.All, is Queued.FinishedHere -> StreamWrite.Written
            is OutboxState.Over -> notWritten(asked.why, 0)
        }

    private fun finTaken(taken: StreamRoom): StreamWrite =
        when (taken) {
            is StreamRoom.Room -> StreamWrite.Written
            is StreamRoom.DeadlinePassed -> cut(0)
            is Gone.Finished -> StreamWrite.Written
            is Gone.PeerStopped, is Gone.ConnectionEnded -> notWritten(taken, 0)
        }

    override fun reset(code: QuicAppErrorCode) {
        verdict.compareAndSet(Verdict.Writing, Verdict.Reset(End.WeReset(code)))
        outbox.resetHere()
        half.reset(code)
    }

    /** The block that owned this stream returned: a direction still open is finished. */
    suspend fun complete() {
        if (plainState() == PlainState.Open) writeEnd()
    }

    /** The direction's state now, read for a failure's report only. */
    internal fun report(): String =
        "stream $id send: verdict ${when (val now = verdict.load()) {
            is Verdict.Writing -> "writing"
            is Verdict.Reset -> "reset"
            is Verdict.Failed -> "failed ${now.why}"
        }}; ${outbox.report()}"

    /** Whether this direction is still open: not finished, reset or failed. */
    fun plainState(): PlainState = if (verdict.load() !is Verdict.Failed && outbox.isOpen()) PlainState.Open else PlainState.Done

    /** Its block ended with this direction open: it is reset with [QuicAbortCodes.writeCut]. */
    fun cut() {
        if (plainState() == PlainState.Open) reset(codes.writeCut)
    }

    /** The deadline passed with [taken] bytes queued: the direction is reset, so the peer reads no part as the whole. */
    private fun cut(taken: Int): StreamWrite.NotWritten {
        val why = Gone.DeadlinePassed(taken.toLong())
        if (!failed(why)) return stays()
        reset(codes.writeCut)
        return why
    }

    private fun over(
        why: Gone.Over,
        taken: Int,
    ): StreamWrite =
        when (why) {
            is Gone.Finished -> Gone.Finished
            is Gone.PeerStopped, is Gone.ConnectionEnded -> notWritten(why, taken)
        }

    /** The first failure ends the direction and stays. */
    private fun notWritten(
        why: Gone.Over,
        taken: Int,
    ): StreamWrite.NotWritten {
        val failure =
            when (why) {
                is Gone.PeerStopped -> Gone.PeerStopped(why.code)
                is Gone.ConnectionEnded -> Gone.ConnectionEnded(why.end)
                is Gone.Finished -> return Gone.Finished
            }
        return if (failed(failure)) failure else stays()
    }

    /** Whether [why] is the first failure; a reset of ours is not one. */
    private fun failed(why: StreamWrite.NotWritten): Boolean {
        while (true) {
            val now = verdict.load()
            if (now is Verdict.Failed) return false
            if (verdict.compareAndSet(now, Verdict.Failed(why))) return true
        }
    }

    /** The failure that ended the direction first. */
    private fun stays(): StreamWrite.NotWritten =
        when (val first = verdict.load()) {
            is Verdict.Failed -> first.why
            is Verdict.Writing, is Verdict.Reset -> raise(Raised.StreamClosed(id, QuicStreamSide.Write), QuicCloseCircumstance.Ended)
        }
}

/** What a send that could not finish at once goes on with: its turn to come, or the sender held since the outbox's count stood at [Held.start]. */
private sealed interface Waits {
    data object Turn : Waits

    /** The sender held, with nothing queued yet. */
    data object HeldWhole : Waits

    class Held(
        val start: Long,
    ) : Waits
}

private val SENDER_IN_USE = Busy(BusyKind.Sender)
private val NO_ROOM = Busy(BusyKind.FlowWindow)
