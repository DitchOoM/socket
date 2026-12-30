@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.io.decode.DecodeCost
import com.ditchoom.io.decode.DecodePlace
import com.ditchoom.io.decode.decodeCost
import com.ditchoom.io.decode.keptAcross
import com.ditchoom.io.loop.Queue
import com.ditchoom.quic.QuicFrameFailure
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.ReceivedFrame
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.observe.Landed
import com.ditchoom.quic.quiche.core.observe.OpPlace
import com.ditchoom.quic.quiche.core.observe.delivered
import com.ditchoom.quic.quiche.core.stream.Awaits
import com.ditchoom.quic.quiche.core.stream.NoStop
import com.ditchoom.quic.quiche.core.stream.Retry
import com.ditchoom.quic.quiche.core.stream.StreamTable
import com.ditchoom.quic.quiche.core.stream.Streams
import com.ditchoom.quic.quiche.core.stream.Waiter
import com.ditchoom.trace.BlockedLoop
import com.ditchoom.trace.Evidence
import com.ditchoom.trace.FlightEvidence
import kotlinx.coroutines.Runnable
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * The suspend reads of a stream, on the receiver's mechanism: a parked read takes a receiver's place. The loop reads what
 * quiche holds into the stream's one buffer ([ReadLend]) and lends it to the read, whose block runs on it; the loop
 * reads nothing while no read is parked, so the stream's flow-control window stays shut until the next read. A read
 * allocates no buffer, and the loop allocates nothing to answer it.
 *
 * What a keeping read's block left stays in the buffer, and the loop reads after it: the next read is lent the kept
 * bytes and what arrived since as one piece, once it has as many as it needs. The stream's end is answered once
 * nothing is kept, and until then this stays the stream's parked reader, so the connection's end finds what it keeps.
 */
@Queue
internal class ReadInbox(
    private val connection: CoreConnection,
    private val stream: QuicStreamId,
) : ConnWork(),
    Waiter,
    Bounded,
    Reading.Opened {
    private val buffer = ReadLend(connection, stream, this)

    /** Whether this is queued to run inside already: a work is queued once at a time. */
    private val scheduled = AtomicInt(0)

    private fun refusedBy(code: Int) = ReadEnd.Ended(ReadNext.Refused(Raised.ReadRefused(stream, code)))

    /** Inside only: the deadline of the read [leaseFor] that parked, and the stream's end. */
    private var lease: Lease = Lease.None
    private var leaseFor: ReadHold = ReadHold.Idle
    private var end: ReadEnd = ReadEnd.Open

    /**
     * Parks until the stream has what the read [want]s in one piece, its end, or [bound]; after the connection's end,
     * what it held for the stream.
     */
    suspend fun next(
        bound: Duration,
        place: CallerPlace,
        want: ReadWant,
        question: Question,
    ): ReadNext = connection.readNext(buffer.apply { readsAt(place) }, bound, place, want, question)

    /** The caller took [next], which [next] answered: see [ReadLend.took]. */
    fun took(next: ReadNext): ReadNext = buffer.took(next)

    /** The read's block is done with [bytes], which [next] answered, and the next read needs [need]: see [ReadLend.done]. */
    fun done(
        bytes: ReadBuffer,
        unread: Unread,
        need: Int,
        bound: Int,
    ) = buffer.done(bytes, unread, need, bound)

    val room: Int get() = buffer.bytes.room

    /** The caller's: the slot a receive holds its frames in, made for the stream's first frame. */
    private var frames: FrameHolder = FrameHolder.Unmade

    /** The caller's: [value], the frame a receive decoded, in the stream's one slot. */
    fun <T> received(value: T): ReceivedFrame<T> = frames.made { frames = it }.holding(value)

    /** A receive's block has the frame in [bytes] until [frameDone]: see [ReadLend.holdsFrame]. */
    fun holdsFrame(bytes: ReadBuffer) = buffer.holdsFrame(bytes)

    /** A receive's block is done with its frame: see [ReadLend.frameDone]. */
    fun frameDone() = buffer.frameDone()

    /** The stream reads no more (a stop): a parked read meets the close, and the buffer goes back. */
    fun letGo() = buffer.letGo()

    /** A receiver takes the stream, unless a read's block has its bytes: see [ReadLend.passOn]. */
    fun passOn(): Pass = buffer.passOn()

    /** The receiver [passOn] was for never came to be. */
    fun unpass() = buffer.unpass()

    /** The receiver that took the stream asks for what is kept, which is in [kept] once it is told [PassedOn.Taken]: see [ReadLend.passedTo]. */
    fun passedTo(ready: Runnable): PassedOn = buffer.passedTo(ready)

    fun kept(): LentBytes = buffer.kept()

    /** Inside: the reads' deadline goes with the stream. */
    fun passedOn() = letLeaseGo()

    /** The receiver that took the stream ended before it took what is kept: the buffer goes back. */
    fun dropPassed() = buffer.leave()

    /** Inside: the stream's end as the reads met it, for the receiver that took the stream. */
    fun endMet(): ReadEnd = end

    override fun left() = buffer.readerLeft()

    override fun waitsForBytes(): Boolean = buffer.now() is ReadHold.Waiting

    /**
     * Inside: the stream gave its end to a read (its bytes came with the FIN or a reset, or the end was answered): the end is the
     * stream's answer to every read after, and a stop would replace it with ours.
     */
    fun endGiven(): Boolean =
        when (buffer.now()) {
            is ReadHold.LentLast, is ReadHold.Spent, is ReadHold.SpentLent -> true
            is ReadHold.Idle, is ReadHold.Waiting, is ReadHold.Lent, is ReadHold.EndedLent,
            is ReadHold.EndedKept, is ReadHold.BeingRested, is ReadHold.Passing,
            is ReadHold.Leaving, is ReadHold.LeavingLent, is ReadHold.Left,
            -> end is ReadEnd.Ended
        }

    fun holdNow(): ReadHold = buffer.now()

    fun schedule(place: CallerPlace) {
        scheduled(place)
    }

    /** [schedule], saying where this went: queued already when it was. */
    fun scheduled(place: CallerPlace): OpPlace = if (scheduled.compareAndSet(0, 1)) connection.placed(this, place) else OpPlace.Queued

    override fun run(inside: Inside) {
        scheduled.store(0)
        guarded({
            when (failed(it)) {
                Retry.Settled -> inside.streams.unpark(stream, this)
                // The buffer still has bytes: the connection's end finds it here.
                Retry.Held, Retry.Again -> parks(inside.streams, Awaits.Nothing)
            }
        }) {
            when (val state = inside.streams.state) {
                is Streams.Ended -> return connectionEnded(state.end)
                is Streams.Live -> Unit
            }
            val waiting =
                when (val now = buffer.now()) {
                    is ReadHold.Leaving -> return leave(inside.streams)
                    is ReadHold.Waiting -> now
                    is ReadHold.Idle -> {
                        // No read waits: the deadline of one that did is let go, and a stream that ended with nothing kept settles.
                        if (leaseFor !== now) letLeaseGo()
                        when (settledOr()) {
                            Retry.Settled -> inside.streams.unpark(stream, this)
                            // The stream goes on and holds its buffer for the next read, which may never come (its caller was cancelled as
                            // it parked): the connection's end finds only the readers parked in the table, so this is parked as the place-holder.
                            Retry.Held, Retry.Again -> parks(inside.streams, Awaits.Nothing)
                        }
                        return
                    }
                    // A last read's return freed the buffer itself: only the stream's entry is left to let go.
                    is ReadHold.Spent -> {
                        if (leaseFor !== now) letLeaseGo()
                        inside.streams.unpark(stream, this)
                        return
                    }
                    is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent,
                    is ReadHold.EndedKept, is ReadHold.BeingRested, is ReadHold.Passing,
                    is ReadHold.LeavingLent, is ReadHold.Left, is ReadHold.SpentLent,
                    -> {
                        if (leaseFor !== now) letLeaseGo()
                        return
                    }
                }
            when (end) {
                is ReadEnd.Open -> if (inside.streams.isSpent(stream)) end = readEndOf(ScopedRead.End.PeerFinished)
                is ReadEnd.Ended -> Unit
            }
            when (val now = end) {
                is ReadEnd.Ended ->
                    if (buffer.bytes.from == buffer.bytes.until) {
                        if (answered(waiting, now.answer) == Retry.Settled) inside.streams.unpark(stream, this)
                        return
                    }
                is ReadEnd.Open -> Unit
            }
            when (drain(inside.streams)) {
                Retry.Again -> {
                    parks(inside.streams, Awaits.Reply)
                    when (val now = buffer.now()) {
                        is ReadHold.Waiting -> if (leaseFor !== now) arm(now, inside)
                        is ReadHold.Idle, is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent,
                        is ReadHold.EndedKept, is ReadHold.BeingRested,
                        is ReadHold.Passing, is ReadHold.Leaving, is ReadHold.LeavingLent, is ReadHold.Left, is ReadHold.Spent,
                        is ReadHold.SpentLent,
                        -> Unit
                    }
                    // A session's end asked for a stop once the stream was found empty: this read just found it so.
                    val entry = inside.streams.entryOf(stream)
                    val stopAsked = entry.stopAfterLooking
                    if (stopAsked !== NoStop && buffer.now() is ReadHold.Waiting) {
                        entry.stopAfterLookingDone()
                        stopAsked.run()
                    }
                }
                Retry.Held -> parks(inside.streams, Awaits.Nothing)
                // A read parked on an earlier run is still the entry's reader: it leaves, so the spent entry goes.
                Retry.Settled -> inside.streams.unpark(stream, this)
            }
        }
    }

    private fun parks(
        table: StreamTable,
        awaits: Awaits,
    ) = table.park(stream, this, awaits) { streamGone() }

    /**
     * Inside: the stream is spent, so nothing more comes to this reader. A read that waits is answered the end, or that what is kept is all
     * there is; with none, the buffer goes back, or with bytes kept once the next read took them or the stream's block ended.
     * No order known today comes here, as a stream with a reader keeps its entry: it is here so that one that does loses nobody.
     */
    private fun streamGone() {
        val met =
            when (val now = end) {
                is ReadEnd.Ended -> now
                // How the peer's side ended was never learnt, so nobody is told that all of its bytes came.
                is ReadEnd.Open -> readEndOf(ScopedRead.End.ConnectionEnded(publicEndOf(ConnEnd.Released))).also { end = it }
            }
        when (val now = buffer.now()) {
            is ReadHold.Waiting -> if (buffer.bytes.kept() == 0) answered(now, met.answer) else unmet(now, met)
            is ReadHold.Idle, is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent,
            is ReadHold.EndedKept, is ReadHold.BeingRested, is ReadHold.Passing,
            is ReadHold.Leaving, is ReadHold.LeavingLent, is ReadHold.Left, is ReadHold.Spent, is ReadHold.SpentLent,
            -> settledOr()
        }
    }

    override fun retry(table: StreamTable): Retry {
        var answer = Retry.Settled
        guarded({ answer = failed(it) }) {
            answer =
                when (buffer.now()) {
                    is ReadHold.Leaving -> {
                        letLeaseGo()
                        buffer.leave()
                        Retry.Settled
                    }
                    is ReadHold.Left, is ReadHold.Spent, is ReadHold.SpentLent -> Retry.Settled
                    // The receiver that took the stream parks in this one's place once it took what is kept.
                    is ReadHold.Passing -> Retry.Held
                    is ReadHold.Idle, is ReadHold.Waiting, is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent,
                    is ReadHold.EndedKept, is ReadHold.BeingRested, is ReadHold.LeavingLent,
                    -> drain(table)
                }
        }
        return answer
    }

    /**
     * Answers a parked read with what the buffer keeps and what quiche holds for the stream after it, once they are
     * as many as the read needs, or with the stream's end. With no read parked nothing is read; what was read for a
     * read that still waits for more, or that was cancelled as it landed, is kept for the next.
     */
    private fun drain(table: StreamTable): Retry {
        val waiting =
            when (val now = buffer.now()) {
                is ReadHold.Waiting -> now
                is ReadHold.Idle, is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent,
                is ReadHold.EndedKept, is ReadHold.BeingRested, is ReadHold.Passing,
                is ReadHold.LeavingLent, is ReadHold.Leaving, is ReadHold.Left, is ReadHold.Spent, is ReadHold.SpentLent,
                -> return settledOr()
            }
        val bytes = buffer.bytes
        // The want is the read's real need; what the buffer can show in one piece is its room, and a read that needs more grows it as it gives back.
        val need = minOf(waiting.want.need, bytes.room)
        if (bytes.from + need > bytes.room || bytes.room - bytes.until < bytes.room / 4) bytes.compact()
        when (end) {
            is ReadEnd.Open -> table.fill(stream, bytes, { why -> end = readEndOf(why) }) { code -> end = refusedBy(code) }
            is ReadEnd.Ended -> Unit
        }
        val from = bytes.from
        val until = bytes.until
        val length = until - from
        val met = end
        if (length < need) {
            return when (met) {
                // A full buffer cannot happen here: a read needs no more than the buffer's room, grown by its caller.
                is ReadEnd.Open -> Retry.Again
                is ReadEnd.Ended ->
                    if (length == 0) {
                        if (met.finished()) connection.counts.facts.delivered(stream.id, 0, true)
                        answered(waiting, met.answer)
                    } else {
                        unmet(waiting, met)
                    }
            }
        }
        letLeaseGo()
        connection.counts.facts.delivered(stream.id, length, met is ReadEnd.Ended && met.finished())
        val decoded = decodeOnLoop(waiting, from, until)
        val landed = buffer.lend(waiting, from, until, lentAs(waiting.want.unread, met), decoded)
        // Published (or not) by the lend: what is left here belongs to no read.
        decodedValue = Unit
        brokenBy = QuicFrameFailure.Unframed
        return when (landed) {
            Landed.First -> settledOr()
            // Its read was cancelled as they landed: the bytes are kept for the next read, the end after them.
            Landed.Late -> Retry.Held
        }
    }

    /** The receive the parked read belongs to, if it is one: made by the stream's first receive. */
    private var asking: AskHold = NoAsk

    /** The reader's: what the loop may do for the receive about to park, which asks for [decoder]'s next frame and nothing before it answers. */
    fun ask(
        decoder: Decoder<*>,
        framing: FrameDetector,
        bound: Int,
    ): Question =
        when (val made = asking) {
            is Asking -> made.ask.ask(decoder, framing, bound)
            is NoAsk -> FrameAsk().also { asking = Asking(it) }.ask(decoder, framing, bound)
        }

    /** The reader's: what the loop did for the read that just came back. */
    fun asked(): AskHold = asking

    /** Loop only: the value [decodeOnLoop] decoded for the read this pass looked at, until its lend published or dropped it. */
    private var decodedValue: Any = Unit
    private var brokenBy: QuicFrameFailure = QuicFrameFailure.Unframed

    /**
     * Inside, by the move that lent a read its bytes: what the loop did for that read's [question] goes to the stream's ask, which
     * the read's caller reads once it resumes. Only the read whose move won gets here, and no other read can have made the
     * ask its own before it resumes, so the ask holds nothing but this read's answer.
     */
    fun publish(
        question: Question,
        answer: LoopAnswer,
    ) {
        question.published(answer, decodedValue, brokenBy)
    }

    /**
     * Inside: [waiting], the parked read this pass looked at, is a receive ([Waiting.question]) and the frame at the start of what is
     * held is whole and small enough for the loop's turn ([DecodePolicy.place]): it is decoded here, in the pass that read it, with
     * what that read asked, and the reader is answered the value with the position past the frame. A frame that is only partly held,
     * or large, is the reader's, as every frame was. What it decoded is kept here, and published by the lend that moves [waiting]
     * (see [publish]): a read cancelled while this looked, and replaced by one that asks for something else, is never answered it,
     * and its decode is dropped with the lend that comes too late. The decode runs on what the decoder is for, a function of the
     * frame's bytes: decoded again for the next read it costs the loop's turn and nothing else.
     * What the loop did.
     */
    private fun decodeOnLoop(
        waiting: ReadHold.Waiting,
        from: Int,
        until: Int,
    ): LoopAnswer {
        val question =
            when (val asked = waiting.question) {
                is FrameQuestion -> asked
                is NoQuestion -> return LoopAnswer.None
            }
        // The read was cancelled since this looked: the lend would come too late, so nothing is decoded for it.
        if (buffer.now() !== waiting) return LoopAnswer.None
        val view = buffer.bytes.answer.bytes
        buffer.bytes.shows(from, until)
        val total = question.ask.look.wholeBytes(view, question.framing, question.bound)
        if (total < 0) return LoopAnswer.None
        val decoder = question.decoder
        val policy = connection.decodePolicy
        val placement = connection.decodePlacement
        val reprobesBefore = placement.reprobes
        if (placement.place(policy, decoder, total) != DecodePlace.Loop) return LoopAnswer.None
        if (placement.reprobes != reprobesBefore) connection.counts.decodeReprobed()
        val clock = connection.clocks.monotonic
        val began = clock.now().raw
        val value =
            decodeHeld(decoder, view, total) { failure ->
                brokenBy = failure
                return LoopAnswer.Broke
            }
        val took = clock.now().raw - began
        connection.counts.frameDecodedInside()
        val demotedBefore = placement.demotions
        val restoredBefore = placement.restored
        if (placement.settle(policy, decoder, total, took)) overran(decoder, decoder.decodeCost(), total, took)
        if (placement.demotions != demotedBefore) connection.counts.decoderDemoted()
        if (placement.restored != restoredBefore) connection.counts.decoderRestored()
        decodedValue = decoder.keptAcross(value)
        return LoopAnswer.Decoded
    }

    /** A decode took longer than its cost class said: kept as the flight evidence of a loop held, and counted. */
    private fun overran(
        decoder: Decoder<*>,
        cost: DecodeCost,
        bytes: Int,
        took: Long,
    ) {
        connection.counts.decodeOverran()
        when (FlightEvidence.current()) {
            is Evidence.Off -> Unit
            is Evidence.Keeping ->
                FlightEvidence.add(
                    BlockedLoop(
                        loop = "the loop of the connection",
                        connection = connection.identity.session.hex,
                        code = "the decode of a $bytes-byte frame by ${decoder::class.simpleName ?: "a codec"}, declared $cost",
                        held = took.nanoseconds,
                    ),
                )
        }
    }

    /**
     * Answers [waiting], the parked read this looked at, that the stream gives no more than it keeps, which is fewer than
     * the read needs. A read parked since its caller was cancelled may need fewer: it is not answered here, and this
     * stays the stream's reader, scheduled again by that read's park, so the loop's next look lends it what is kept.
     */
    private fun unmet(
        waiting: ReadHold.Waiting,
        met: ReadEnd.Ended,
    ): Retry {
        letLeaseGo()
        buffer.answer(waiting, met.unmet)
        return Retry.Held
    }

    /** Answers [waiting], the parked read this looked at, with [next], no bytes lent. */
    private fun answered(
        waiting: ReadHold.Waiting,
        next: ReadNext,
    ): Retry {
        letLeaseGo()
        buffer.answer(waiting, next)
        return settledOr()
    }

    /** For a stream no read waits on: held while it goes on, settled once it ended and nothing of it is kept; its buffer goes back then, or when the block that has it returns. */
    private fun settledOr(): Retry =
        when (val now = end) {
            is ReadEnd.Open -> Retry.Held
            is ReadEnd.Ended -> buffer.spent(now)
        }

    private fun arm(
        waiting: ReadHold.Waiting,
        inside: Inside,
    ) {
        letLeaseGo()
        leaseFor = waiting
        lease = connection.deadlines.arm(this, waiting.bound, inside)
        connection.ops.parked(waiting.mark, stream.id, waiting.bound)
    }

    private fun letLeaseGo() {
        lease = connection.deadlines.disarm(lease)
        leaseFor = ReadHold.Idle
    }

    /** Inside: the bound of the read that parked passed while it still waited. */
    fun expired(inside: Inside) {
        when (val now = buffer.now()) {
            is ReadHold.Waiting ->
                if (now === leaseFor) {
                    letLeaseGo()
                    buffer.answer(now, ReadNext.DeadlinePassed)
                }
            is ReadHold.Idle, is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent,
            is ReadHold.EndedKept, is ReadHold.BeingRested, is ReadHold.Passing,
            is ReadHold.Leaving, is ReadHold.LeavingLent, is ReadHold.Left, is ReadHold.Spent, is ReadHold.SpentLent,
            -> Unit
        }
    }

    /** The stream let this go: the buffer goes back, and the stream's slot no longer waits on it. */
    private fun leave(table: StreamTable) {
        letLeaseGo()
        buffer.leave()
        table.unpark(stream, this)
    }

    /** The stream's reads are refused from here: the read that waits now is answered so, as is every read after. */
    private fun failed(failure: Exception): Retry {
        val refused = ReadNext.Refused(Raised.Thrown(failure))
        end = ReadEnd.Ended(refused)
        return when (val now = buffer.now()) {
            is ReadHold.Waiting -> answered(now, refused)
            is ReadHold.Idle, is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent,
            is ReadHold.EndedKept, is ReadHold.BeingRested, is ReadHold.Passing,
            is ReadHold.Leaving, is ReadHold.LeavingLent, is ReadHold.Left, is ReadHold.Spent, is ReadHold.SpentLent,
            -> {
                letLeaseGo()
                settledOr()
            }
        }
    }

    /** The connection ended: a parked read takes what the end held; the buffer goes back once no block has it. */
    override fun connectionEnded(end: ConnEnd) {
        lease = connection.deadlines.abandon(lease)
        leaseFor = ReadHold.Idle
        buffer.connectionEnded()
    }

    override fun gone(end: ConnEnd) {
        scheduled.store(0)
        connectionEnded(end)
    }
}

/** Whether this end is the peer's FIN, which came with the bytes a read was lent or after the last of them. */
private fun ReadEnd.Ended.finished(): Boolean {
    val ended = answer
    return ended is ReadNext.Ended && ended.end == ScopedRead.End.PeerFinished
}
