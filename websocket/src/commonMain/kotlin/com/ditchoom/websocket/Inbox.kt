@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.ReadView
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.Utf8Check
import com.ditchoom.buffer.Utf8Checked
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.forEachRunInPlace
import com.ditchoom.buffer.readText
import com.ditchoom.io.message.Boundary
import com.ditchoom.io.message.MessageEnd
import com.ditchoom.io.message.MessageLimit
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.call.StreamState
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.resume

/** The one run of a kept piece, read in place: an inlet keeps a piece as one run. */
private fun ByteSegments.onlyRun(): ReadBuffer {
    var only: ReadBuffer = ReadBuffer.EMPTY_BUFFER
    var runs = 0
    forEachRunInPlace {
        only = it
        runs++
    }
    check(runs <= 1) { "a kept piece is one run; this one has $runs" }
    return only
}

/** The one run of a kept message as a view of its own, for the application: refused once the message is given back. */
private fun ByteSegments.lentRun(): ReadBuffer {
    var only: ReadBuffer = ReadBuffer.EMPTY_BUFFER
    forEachRun { only = it }
    return only
}

/** What [Inbox.nextPieceNow] answers when the piece is not there yet. */
internal object NotNow

/** Stands for "no overrun yet": compared by identity, never read. */
private val NotOver = End.Overrun(Limit.MessageBytes, 0L)

/** The wake before the first piece: nothing to wake. */
private val NoLane = LaneWake { }

/** The assembly buffer's first size, grown by doubling to what the largest whole message needs. */
private const val ASSEMBLY_START = 4096

/**
 * The pieces of messages from the lane (one producer) to the reader (one at a time): a ring of [capacity] pieces with no lock, which
 * the connection sets to one, so the memory held for the reader is one piece. A reader parks on one continuation, the lane wakes it.
 * The lane offers a piece only when [hasRoom]; the slot is given back when the reader's block for that piece ends, and the lane woken
 * (the carrier's wake) so the piece it was holding is offered again. The end comes after every piece before it, and is a separate
 * signal: [awaitEnd] never takes the reader's wake-up, and any number of callers may wait on it.
 *
 * Two reads sit on the same pieces: [nextPieceNow] and [lend] lend each in place, and the whole-message read ([receive], [receiveEach]) is built
 * on it: a message of one piece is lent in place, a longer one is copied piece by piece into one reused buffer of at most [wholeLimit].
 * A message past a limit ends its read as [End.Overrun], and [refuse] closes the connection with 1009.
 */
internal class Inbox(
    private val capacity: Int,
    private val wholeLimit: Long,
    private val memory: BufferFactory,
    private val refuse: (End.Overrun) -> Unit,
    first: Long = 0L, // the index of the first piece: 64 bits, so no count of pieces wraps; a test starts it high
) {
    private val kinds = IntArray(capacity)
    private val boundaries = IntArray(capacity)

    // Raw handles of the kept pieces ([EMPTY_PIECE] for an empty one): an array of the value class would box each.
    private val items = LongArray(capacity)

    // The buffer library's proof for the message a piece ends: a non-null field of a value class is a plain Int, where an array of the
    // class would box each, so each slot is an object that was allocated once and holds the Int.
    private class ProofSlot {
        var proof: Utf8Checked = Utf8Checked.Empty
    }

    private val proofs = Array(capacity) { ProofSlot() }
    private val head = AtomicLong(first)
    private val tail = AtomicLong(first)
    private val waiter = AtomicReference<CancellableContinuation<Unit>?>(null)
    private val ended = CompletableDeferred<End>()
    private val flow = MutableStateFlow<StreamState>(StreamState.Open)
    private val message = Message()
    private val received = ReceivedMessage(this)

    /** Set by the lane before each piece it offers; the reader wakes the lane on it. */
    private var lane: LaneWake = NoLane

    // ── the reader's place in the stream ─────────────────────────────────────────────────────────────────────────

    /** Whether the text pieces offered were checked by the carrier; set by the lane before the first piece, read by the reader after it. */
    var textCheck: WsTextCheck = WsTextCheck.Checked

    private enum class Where { Between, InMessage }

    private enum class Holds { Nothing, Piece }

    private var where = Where.Between
    private var holds = Holds.Nothing
    private var heldAt = 0L
    private var heldKept = EMPTY_PIECE
    private var heldKind = WsKind.Binary
    private var heldBoundary = Boundary.End
    private var heldBytes: ReadBuffer = ReadBuffer.EMPTY_BUFFER
    private var heldProof = Utf8Checked.Empty
    private var total = 0L
    private var over: End = NotOver
    private var assembly: PlatformBuffer = memory.allocate(ASSEMBLY_START.bytes)

    val state: StateFlow<StreamState> = flow.asStateFlow()

    /** Lane: whether a piece may be offered now. */
    fun hasRoom(): Boolean = tail.load() - head.load() < capacity.toLong()

    /** Lane: false when [capacity] pieces are already waiting. [wake] is how the reader tells the lane it let one go. */
    fun offer(
        kind: WsKind,
        kept: Long,
        boundary: Boundary,
        wake: LaneWake,
        proof: Utf8Checked = Utf8Checked.Empty,
    ): Boolean {
        val t = tail.load()
        if (t - head.load() == capacity.toLong()) return false
        val slot = (t % capacity).toInt()
        kinds[slot] = kind.opcode
        boundaries[slot] = if (boundary == Boundary.End) 1 else 0
        items[slot] = kept
        proofs[slot].proof = proof
        lane = wake
        tail.store(t + 1)
        wakeReader()
        return true
    }

    /** Any thread, the first call wins: no piece after it. */
    fun end(end: End) {
        if (ended.complete(end)) {
            wakeReader()
            if (head.load() == tail.load()) flow.value = StreamState.Ended(end)
        }
    }

    /** Releases every piece nobody received, and the assembly buffer. After the last reader returned. */
    fun discardAll() {
        pieceDone()
        while (true) {
            val h = head.load()
            if (h == tail.load()) break
            val slot = (h % capacity).toInt()
            if (items[slot] != EMPTY_PIECE) byteSegmentsOf(items[slot]).close()
            items[slot] = 0L
            head.store(h + 1)
        }
        assembly.freeNativeMemory()
    }

    /** How the stream ended, once it has; any number of callers, none of which disturbs the reader. */
    suspend fun awaitEnd(): End = ended.await()

    // ── whole messages, on top of the pieces ─────────────────────────────────────────────────────────────────────

    suspend fun receiveEach(each: FlowCollector<WsMessage>): End {
        while (true) {
            if (!take { each.emit(it) }) return failure()
        }
    }

    suspend fun <R> receive(block: suspend (WsMessage) -> R): Outcome<R, Failure> {
        var result: Outcome<R, Failure>? = null
        if (take { result = Outcome.ok(block(it)) }) return result!!
        return Outcome.failed(failure())
    }

    /** Runs [each] on the next whole message and answers true, or false once the stream is over with no message left. */
    private suspend fun take(each: suspend (WsMessage) -> Unit): Boolean {
        if (!openMessage()) return false
        if (pieceOver(heldBytes.remaining())) return false
        message.kind = heldKind
        message.check = textCheck
        message.proof = heldProof
        if (heldBoundary == Boundary.End) {
            // One piece, the common message: lent in place, no copy.
            message.bytes = if (heldKept == EMPTY_PIECE) ReadBuffer.EMPTY_BUFFER else byteSegmentsOf(heldKept).lentRun()
            try {
                each(message)
            } finally {
                message.bytes = ReadBuffer.EMPTY_BUFFER
                where = Where.Between
                pieceDone()
            }
            return true
        }
        assembly.resetForWrite()
        while (true) {
            appendHeld()
            val last = heldBoundary == Boundary.End
            pieceDone()
            if (last) break
            if (!awaitPiece()) {
                where = Where.Between
                return false
            }
            if (pieceOver(heldBytes.remaining())) return false
        }
        assembly.resetForRead()
        message.proof = heldProof // the last piece's: the proof covers the whole message
        try {
            lendAssembled(each)
        } finally {
            message.bytes = ReadBuffer.EMPTY_BUFFER
            where = Where.Between
        }
        return true
    }

    /** Its own function, so that a message of one piece does not pay for this one's frame. */
    private suspend fun lendAssembled(each: suspend (WsMessage) -> Unit) =
        ReadView().over(assembly, 0, assembly.remaining()) {
            message.bytes = it
            each(message)
        }

    /**
     * Counts the held piece's [size] against the whole-message limit. True when it passed it: the read is over (a closing 1009 is
     * owed, the piece is given back).
     */
    private fun pieceOver(size: Int): Boolean {
        total += size
        if (total <= wholeLimit && total <= Int.MAX_VALUE) return false
        overrun(wholeLimit)
        return true
    }

    /** The held piece is copied behind what the assembly holds, which grows (doubling, to what it needs) when it must. */
    private fun appendHeld() {
        val need = assembly.position() + heldBytes.remaining()
        if (need > assembly.capacity) {
            var size = assembly.capacity
            while (size < need) size = if (size >= Int.MAX_VALUE / 2) Int.MAX_VALUE else size * 2
            val grown = memory.allocate(size.bytes)
            assembly.resetForRead()
            grown.write(assembly)
            assembly.freeNativeMemory()
            assembly = grown
        }
        assembly.write(heldBytes)
    }

    // ── pieces ───────────────────────────────────────────────────────────────────────────────────────────────────

    suspend fun <R> receivePieces(
        limit: MessageLimit,
        block: suspend ReceivedMessage.() -> R,
    ): Outcome<R, Failure> {
        if (!openMessage()) return Outcome.failed(failure())
        received.begin(limit, heldKind)
        try {
            return Outcome.ok(received.block())
        } finally {
            received.finish()
            // A block that did not read to the end leaves its piece held and the message open: both are let go here, and the rest
            // of the message is skipped by the next read.
            pieceDone()
        }
    }

    /**
     * The held-or-next piece of the open message without waiting, counted against [limit]: its [Boundary], or the [MessageEnd] that cut
     * the read, or [NotNow] when the piece has not arrived and the stream has not ended, after which [nextPieceWaiting] is called. A
     * call that suspends allocates its continuation even when it does not park, so the piece that is already there is taken by a call
     * that cannot suspend. The piece stays held until [pieceReturned].
     */
    fun nextPieceNow(limit: MessageLimit): Any {
        if (over !== NotOver) return MessageEnd.Cut(over)
        return when (holdNext()) {
            Taken.Nothing -> NotNow
            Taken.Over -> cut()
            Taken.Piece -> accept(limit)
        }
    }

    /** After [nextPieceNow] answered [NotNow]: the same, waiting for the piece. Never [NotNow]. */
    suspend fun nextPieceWaiting(limit: MessageLimit): Any {
        if (over !== NotOver) return MessageEnd.Cut(over)
        return if (awaitPiece()) accept(limit) else cut()
    }

    private fun cut(): MessageEnd {
        where = Where.Between
        return MessageEnd.Cut(failure())
    }

    private fun accept(limit: MessageLimit): Any {
        total += heldBytes.remaining()
        if (!limit.admits(total)) {
            overrun(limit.size.inWholeBytes)
            return MessageEnd.Cut(over)
        }
        return heldBoundary
    }

    /** Lends the held piece's bytes to [piece]. */
    fun lend(piece: WsPiece) = piece.lend(heldBytes)

    /** The reader is done with the piece that had [boundary]. */
    fun pieceReturned(boundary: Boundary) {
        pieceDone()
        if (boundary == Boundary.End) where = Where.Between
    }

    /** The held piece took the message past [bound]: the stream is over for the reader and a 1009 close is owed. */
    private fun overrun(bound: Long) {
        val overrun = End.Overrun(Limit.MessageBytes, bound)
        over = overrun
        where = Where.Between
        pieceDone()
        refuse(overrun)
    }

    /** The end that ends a read: an overrun the reader met, or how the stream ended. */
    private fun failure(): End = if (over !== NotOver) over else endedWith()

    /**
     * Ready for the first piece of the next message: skips what the last one left unread, waits for its first piece and holds it.
     * False when the stream is over.
     */
    private suspend fun openMessage(): Boolean {
        if (over !== NotOver) return false
        while (where == Where.InMessage) {
            if (!awaitPiece()) {
                where = Where.Between
                return false
            }
            val last = heldBoundary == Boundary.End
            pieceDone()
            if (last) where = Where.Between
        }
        if (!awaitPiece()) return false
        where = Where.InMessage
        total = 0L
        return true
    }

    /** Holds the next piece, waiting for it: true, or false once the stream ended with none left. A held piece stays the one held. */
    private suspend fun awaitPiece(): Boolean {
        while (true) {
            when (holdNext()) {
                Taken.Piece -> return true
                Taken.Over -> return false
                Taken.Nothing -> park()
            }
        }
    }

    private enum class Taken { Piece, Over, Nothing }

    /** Holds the next piece if it is there; never waits. */
    private fun holdNext(): Taken {
        if (holds == Holds.Piece) return Taken.Piece
        val h = head.load()
        if (h != tail.load()) {
            val slot = (h % capacity).toInt()
            heldAt = h
            heldKept = items[slot]
            heldKind = WsKind.ofOpcode(kinds[slot])
            heldBoundary = if (boundaries[slot] == 1) Boundary.End else Boundary.More
            heldProof = proofs[slot].proof
            heldBytes = if (heldKept == EMPTY_PIECE) ReadBuffer.EMPTY_BUFFER else byteSegmentsOf(heldKept).onlyRun()
            holds = Holds.Piece
            return Taken.Piece
        }
        return if (ended.isCompleted && head.load() == tail.load()) Taken.Over else Taken.Nothing
    }

    /**
     * Gives the held piece back: its slot first, so a lane that wakes finds room, then its bytes, then the wake. Safe with none held.
     * This is the credit's return: the carrier's bytes the piece pointed into are free to be overwritten from here on.
     */
    private fun pieceDone() {
        if (holds == Holds.Nothing) return
        holds = Holds.Nothing
        val kept = heldKept
        heldBytes = ReadBuffer.EMPTY_BUFFER
        items[(heldAt % capacity).toInt()] = 0L
        head.store(heldAt + 1)
        if (kept != EMPTY_PIECE) byteSegmentsOf(kept).close()
        lane.wake()
    }

    @OptIn(ExperimentalCoroutinesApi::class) // read only after the end was seen, so it is complete
    private fun endedWith(): End {
        val end = ended.getCompleted()
        flow.value = StreamState.Ended(end)
        return end
    }

    private suspend fun park() {
        suspendCancellableCoroutine { c ->
            waiter.store(c)
            if (head.load() != tail.load() || ended.isCompleted) {
                if (waiter.compareAndSet(c, null)) c.resume(Unit)
            }
        }
    }

    private fun wakeReader() {
        waiter.exchange(null)?.resume(Unit)
    }

    private class Message : WsMessage {
        override var kind: WsKind = WsKind.Binary
        override var bytes: ReadBuffer = ReadBuffer.EMPTY_BUFFER
        var check: WsTextCheck = WsTextCheck.Checked
        var proof: Utf8Checked = Utf8Checked.Empty

        override fun text(): String {
            // Read in place and put back where it was, so the message can be read again: a slice of the bytes would hold a share of a
            // pooled run that nobody frees.
            val at = bytes.position()
            val n = bytes.remaining()
            try {
                // A text message is one decode: the carrier checked its bytes as they arrived and the buffer library's proof says so, so
                // the decode neither validates nor looks for a substitute. Under a tolerated check nothing was inspected and the lenient
                // read repairs what it finds. A binary message keeps the strict read.
                if (kind != WsKind.Text) return bytes.readText(n, Utf8.Strict)
                if (check !== WsTextCheck.Checked) return bytes.readText(n, Utf8.Lenient)
                return bytes.readText(provenBytes(n))
            } finally {
                bytes.position(at)
            }
        }

        override fun utf8(): WsTextBytes {
            if (kind != WsKind.Text || check !== WsTextCheck.Checked) return WsTextBytes.Unchecked
            return WsTextBytes.Checked(Utf8Bytes(bytes, provenBytes(bytes.remaining())))
        }

        /** The proof for these [n] bytes. A checked text message always carries one that covers it exactly; anything else is a bug in the carrier. */
        private fun provenBytes(n: Int): Utf8Checked {
            check(proof.byteCount == n) { "A checked text message carries a proof for ${proof.byteCount} bytes, not its $n" }
            return proof
        }
    }
}
