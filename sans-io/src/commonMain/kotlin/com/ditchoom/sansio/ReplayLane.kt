@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import kotlin.time.Duration

/**
 * What a session does to keep the inputs of its link: the lane's side of replay recording. [Off] (the default) is one
 * reference compare at each input and nothing else. A [Keeping] lane is made when the transport says it replays, and runs
 * only on the session's lane: the pump's calls in order. It never throws into the session and never changes what the
 * machine is offered.
 */
internal abstract class ReplayLane {
    abstract fun opened(
        rung: RungName,
        now: Nanos,
    )

    abstract fun bytes(
        machine: Machine,
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want

    abstract fun flush(
        machine: Machine,
        out: Outlet,
        now: Nanos,
    ): Next

    abstract fun ended(
        end: Failure,
        now: Nanos,
    )

    /** The caller-side inputs, from any thread. */
    abstract fun reserved(seq: Long)

    abstract fun submitted(
        seq: Long,
        op: Op,
    )

    abstract fun abandoned(
        seq: Long,
        settle: Settle,
    )

    /** The caller gave up the queued place [seq], or was too late. */
    abstract fun queuedCancelled(
        seq: Long,
        cancel: QueuedCancel,
    )

    /** The store settled the append numbered [place] as [how]; any thread. */
    abstract fun stored(
        place: Long,
        how: Settlement,
    )

    /** An offline pass begins at [now], over [taking] new operations. */
    abstract fun offlineBegan(
        now: Nanos,
        taking: Int,
    )

    /** The offline pass is over: it settled [settled] operations. */
    abstract fun offlineEnded(settled: Int)

    abstract fun closeAsked(
        within: Duration,
        code: EndCode,
    )

    abstract fun dialAnswered(
        end: Failure,
        now: Nanos,
    )

    /** A copy of [piece] for [uploadSent] (or [uploadDropped]): taken before the connection is offered the piece, which it may close. */
    abstract fun uploadCopy(piece: ByteSegments): ByteSegments

    /** The connection took the piece of the call at [seq] that [copy] copies. */
    abstract fun uploadSent(
        seq: Long,
        copy: ByteSegments,
    )

    /** The connection did not take the piece [copy] copies. */
    abstract fun uploadDropped(copy: ByteSegments)

    /** The connection was offered step [step] of the call at [seq]'s content and did not take it. */
    abstract fun uploadRefused(
        seq: Long,
        step: Int,
        size: Int,
    )

    /** The connection took the end of the content of the call at [seq]. */
    abstract fun uploadEnded(
        seq: Long,
        trailers: Fields,
    )

    /** The ring numbered [ring] settled [seq] as [how]; any thread. */
    abstract fun handled(
        ring: Int,
        seq: Long,
        how: Settlement,
    )

    /** An int from [live], kept when this keeps. */
    abstract fun nextInt(live: RandomSource): Int

    /** [buffer]'s room filled by [live], kept when this keeps. */
    abstract fun fill(
        live: RandomSource,
        buffer: WriteBuffer,
    )

    object Off : ReplayLane() {
        override fun opened(
            rung: RungName,
            now: Nanos,
        ) = Unit

        override fun bytes(
            machine: Machine,
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want = machine.onBytes(input, mark, now)

        override fun flush(
            machine: Machine,
            out: Outlet,
            now: Nanos,
        ): Next = machine.onFlush(out, now)

        override fun ended(
            end: Failure,
            now: Nanos,
        ) = Unit

        override fun reserved(seq: Long) = Unit

        override fun submitted(
            seq: Long,
            op: Op,
        ) = Unit

        override fun abandoned(
            seq: Long,
            settle: Settle,
        ) = Unit

        override fun queuedCancelled(
            seq: Long,
            cancel: QueuedCancel,
        ) = Unit

        override fun stored(
            place: Long,
            how: Settlement,
        ) = Unit

        override fun offlineBegan(
            now: Nanos,
            taking: Int,
        ) = Unit

        override fun offlineEnded(settled: Int) = Unit

        override fun closeAsked(
            within: Duration,
            code: EndCode,
        ) = Unit

        override fun dialAnswered(
            end: Failure,
            now: Nanos,
        ) = Unit

        override fun uploadCopy(piece: ByteSegments): ByteSegments = EMPTY

        override fun uploadSent(
            seq: Long,
            copy: ByteSegments,
        ) = Unit

        override fun uploadDropped(copy: ByteSegments) = Unit

        override fun uploadRefused(
            seq: Long,
            step: Int,
            size: Int,
        ) = Unit

        override fun uploadEnded(
            seq: Long,
            trailers: Fields,
        ) = Unit

        override fun handled(
            ring: Int,
            seq: Long,
            how: Settlement,
        ) = Unit

        override fun nextInt(live: RandomSource): Int = live.nextInt()

        override fun fill(
            live: RandomSource,
            buffer: WriteBuffer,
        ) = live.fill(buffer)
    }
}

/** What a copy of no bytes is: no segments (handle 0 is never a real one, and a size of 0 never reads or closes it). */
private val EMPTY: ByteSegments = byteSegmentsOf(0L)

internal class Keeping(
    private val on: Replaying.On,
    private val at: Where.Session,
) : ReplayLane() {
    /** What the machine left unread of the last offer: the front of the next one. */
    private var leftover = 0
    private val inlet = KeepingInlet()
    private val outlet = KeepingOutlet()

    /** The number the next credit is known by: the lane holds no credit, so it holds none after the machine lets one go. */
    private var credited = 0

    override fun opened(
        rung: RungName,
        now: Nanos,
    ) {
        leftover = 0
        on.keep(LinkOpened(at, now, rung))
    }

    override fun bytes(
        machine: Machine,
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        val bytes = input.bytes
        val remaining = bytes.remaining()
        // The layer below offers what was left unread with what is new. Fewer bytes than were left means it dropped some.
        val fresh = remaining - leftover
        val kept = if (fresh >= 0) leftover else remaining
        recordArrived(bytes, kept, maxOf(fresh, 0), mark, now)
        inlet.over = input
        val want = machine.onBytes(inlet, mark, now)
        leftover = input.bytes.remaining()
        on.keep(Wanted(at, want))
        return want
    }

    private fun recordArrived(
        src: ReadBuffer,
        kept: Int,
        size: Int,
        mark: Mark,
        now: Nanos,
    ) {
        if (size == 0) {
            on.keep(Arrived(at, now, mark, kept, EMPTY, 0))
            return
        }
        if (!on.recorder.admits(size)) {
            // The budget is spent: nothing is copied, and the recording says it was cut here.
            on.recorder.refuse(on.clock.now())
            return
        }
        on.keep(Arrived(at, now, mark, kept, on.copy(src, src.position() + kept, size), size))
    }

    override fun flush(
        machine: Machine,
        out: Outlet,
        now: Nanos,
    ): Next {
        on.keep(FlushBegan(at, now))
        outlet.begin(out)
        val next = machine.onFlush(outlet, now)
        outlet.finish(next)
        return next
    }

    override fun ended(
        end: Failure,
        now: Nanos,
    ) {
        on.keep(LinkEnded(at, now, end))
    }

    override fun reserved(seq: Long) = on.keep(Reserved(at, seq))

    override fun submitted(
        seq: Long,
        op: Op,
    ) {
        if (!on.recorder.admits(0)) {
            on.recorder.refuse(on.clock.now())
            return
        }
        val builder = CallBuilder(on.memory, on)
        op.save(builder)
        val call = builder.build()
        on.keep(Submitted(at, seq, call))
    }

    override fun abandoned(
        seq: Long,
        settle: Settle,
    ) = on.keep(Abandoned(at, seq, settle))

    override fun queuedCancelled(
        seq: Long,
        cancel: QueuedCancel,
    ) = on.keep(QueuedCancelled(at, seq, cancel))

    override fun stored(
        place: Long,
        how: Settlement,
    ) = on.keep(StoreAnswered(at, place, how))

    override fun offlineBegan(
        now: Nanos,
        taking: Int,
    ) = on.keep(OfflinePassBegan(at, now, taking))

    override fun offlineEnded(settled: Int) = on.keep(OfflinePassEnded(at, settled))

    override fun closeAsked(
        within: Duration,
        code: EndCode,
    ) = on.keep(CloseAsked(at, within, code))

    override fun dialAnswered(
        end: Failure,
        now: Nanos,
    ) = on.keep(DialAnswered(at, now, end))

    override fun uploadCopy(piece: ByteSegments): ByteSegments {
        val size = piece.size.inWholeBytes.toInt()
        if (size == 0) return EMPTY
        if (!on.recorder.admits(size)) {
            on.recorder.refuse(on.clock.now())
            return EMPTY
        }
        return on.copyOf(piece)
    }

    override fun uploadSent(
        seq: Long,
        copy: ByteSegments,
    ) {
        if (copy != EMPTY) on.keep(UploadSent(at, seq, copy, copy.size.inWholeBytes.toInt()))
    }

    override fun uploadDropped(copy: ByteSegments) {
        if (copy != EMPTY) copy.close()
    }

    override fun uploadRefused(
        seq: Long,
        step: Int,
        size: Int,
    ) = on.keep(UploadRefused(at, seq, step, size))

    override fun uploadEnded(
        seq: Long,
        trailers: Fields,
    ) {
        var size = 0L
        for (i in 0 until trailers.size) size += trailers.value(i).remaining()
        if (!on.recorder.admits(size.toInt())) {
            on.recorder.refuse(on.clock.now())
            return
        }
        on.keep(UploadEnded(at, seq, KeptFields.copyOf(trailers, on.memory)))
    }

    override fun handled(
        ring: Int,
        seq: Long,
        how: Settlement,
    ) = on.keep(MessageHandled(at, ring, seq, how))

    override fun nextInt(live: RandomSource): Int {
        val value = live.nextInt()
        if (!on.recorder.admits(Int.SIZE_BYTES)) {
            on.recorder.refuse(on.clock.now())
            return value
        }
        val chunk = on.memory.allocate(Int.SIZE_BYTES.bytes)
        chunk.writeInt(value)
        chunk.resetForRead()
        on.keep(RandomUsed(at, byteSegmentsOfChunk(chunk), Int.SIZE_BYTES))
        return value
    }

    override fun fill(
        live: RandomSource,
        buffer: WriteBuffer,
    ) {
        val size = buffer.remaining()
        if (size == 0) return
        if (!on.recorder.admits(size)) {
            on.recorder.refuse(on.clock.now())
            live.fill(buffer)
            return
        }
        val chunk = on.memory.allocate(size.bytes)
        live.fill(chunk)
        chunk.resetForRead()
        buffer.write(chunk, 0, size)
        on.keep(RandomUsed(at, byteSegmentsOfChunk(chunk), size))
    }

    /**
     * The number [credit] is known by in this recording, in the order the machine made them; its releases are kept from now on.
     * The number lives in the credit's own tap, so finding it costs one type check however many credits a connection has
     * made, and the lane holds nothing of a credit its machine has let go of.
     */
    internal fun numbered(credit: Credit): Int {
        val known = credit.tap
        if (known is Numbered && known.lane === this) return known.number
        val number = credited++
        credit.tap = Numbered(this, number)
        return number
    }

    private class Numbered(
        val lane: Keeping,
        val number: Int,
    ) : CreditTap {
        override fun released(bytes: Long) {
            lane.on.keep(Released(lane.at, number, bytes))
        }
    }

    private inner class KeepingInlet : Inlet {
        var over: Inlet = Unset

        override val bytes: ReadBuffer get() = over.bytes

        override fun keep(length: Int): ByteSegments = over.keep(length)

        override fun keep(
            length: Int,
            credit: Credit,
        ): ByteSegments {
            val _ = numbered(credit)
            return over.keep(length, credit)
        }
    }

    private object Unset : Inlet {
        override val bytes: ReadBuffer get() = ReadBuffer.EMPTY_BUFFER

        override fun keep(length: Int): ByteSegments = throw NoOfferToKeep()

        override fun keep(
            length: Int,
            credit: Credit,
        ): ByteSegments = throw NoOfferToKeep()
    }

    /**
     * The machine's outlet: the pump's, with what the machine asked and what it wrote summed up. What it wrote is one stream, in
     * the order it is sent: its writes in the buffer, and each body it linked where it was linked. A body a link copies into
     * the buffer and one it keeps by reference are the same bytes in that stream, so a recording made on one transport is
     * played on another.
     */
    private inner class KeepingOutlet : Outlet {
        private var over: Outlet = NoOutlet
        private val written = ArrayList<WriteBuffer>(1)
        private var from = 0

        /** Where the buffer's writes not yet in the stream start. */
        private var mark = 0
        private var cuts = 0
        private var links = 0
        private var hash = 0L

        /** How many bytes the stream holds. */
        private var count = 0L

        /** The stream's copies, when the recording keeps the bytes: in order, each owned until [finish]. */
        private val kept = ArrayList<ByteSegments>(2)
        private val keeps get() = on.sent == SentBytes.Keep

        fun begin(out: Outlet) {
            over = out
            written.clear()
            cuts = 0
            links = 0
            hash = 0L
            count = 0L
            kept.clear()
        }

        override fun buffer(): WriteBuffer {
            val buffer = over.buffer()
            if (written.isEmpty()) {
                written.add(buffer)
                from = buffer.position()
                mark = from
                on.keep(RoomGiven(at, buffer.remaining()))
            }
            return buffer
        }

        override fun cut(mark: Mark) {
            val place = count + if (written.isEmpty()) 0 else written[0].position() - this.mark
            hash = mix(mix(hash, place), mark.raw.toLong())
            cuts++
            over.cut(mark)
        }

        override fun link(
            body: ByteSegments,
            mark: Mark,
        ): Put {
            val size = body.size.inWholeBytes
            if (written.isNotEmpty()) seal(written[0].position())
            // The body is read before the link: a link that takes it may close it at once.
            var summed = hash
            body.forEachRun { for (i in it.position() until it.limit()) summed = mix(summed, it[i].toLong()) }
            val copy = if (keeps && size > 0) on.copyOf(body) else EMPTY
            val put = over.link(body, mark)
            val taken = put == Put.Taken
            links++
            if (taken) {
                hash = mix(mix(summed, size), mark.raw.toLong())
                count += size
                if (copy != EMPTY) kept.add(copy)
            } else if (copy != EMPTY) {
                copy.close()
            }
            if (written.isNotEmpty()) this.mark = written[0].position()
            on.keep(LinkAnswered(at, size, put))
            return put
        }

        /** The machine's writes from [mark] to [to] join the stream. */
        private fun seal(to: Int) {
            val buffer = written[0]
            val n = to - mark
            if (n <= 0) return
            // Only a buffer that can be read back is summed or kept; the length and the cuts are kept for any.
            if (buffer is ReadBuffer) {
                for (i in mark until to) hash = mix(hash, buffer[i].toLong())
                if (keeps) {
                    val chunk = on.memory.allocate(n.bytes)
                    chunk.write(buffer, mark, n)
                    chunk.resetForRead()
                    kept.add(byteSegmentsOfChunk(chunk))
                }
            }
            count += n
            mark = to
        }

        /** The turn is over: what was written is kept when asked, and what the machine answered. */
        fun finish(next: Next) {
            if (written.isNotEmpty()) seal(written[0].position())
            if (keeps) keepBytes()
            on.keep(FlushEnded(at, count.toInt(), cuts, links, hash, next))
        }

        private fun keepBytes() {
            val total = kept.sumOf { it.size.inWholeBytes }.toInt()
            if (!on.recorder.admits(total)) {
                on.recorder.refuse(on.clock.now())
                for (k in kept) k.close()
                kept.clear()
                return
            }
            if (total == 0) {
                on.keep(BytesSent(at, EMPTY, 0))
                return
            }
            val chunk = on.memory.allocate(total.bytes)
            for (k in kept) {
                k.forEachRun { chunk.write(it, it.position(), it.remaining()) }
                k.close()
            }
            kept.clear()
            chunk.resetForRead()
            on.keep(BytesSent(at, byteSegmentsOfChunk(chunk), total))
        }
    }

    private object NoOutlet : Outlet {
        override fun buffer(): WriteBuffer = throw NoTurnToWrite()

        override fun cut(mark: Mark) = throw NoTurnToWrite()

        override fun link(
            body: ByteSegments,
            mark: Mark,
        ): Put = throw NoTurnToWrite()
    }

    private companion object {
        /** FNV-1a over longs: order matters, and a byte changes it. */
        fun mix(
            hash: Long,
            value: Long,
        ): Long = (hash xor value) * -0x100000001b3L
    }
}

/** What a [Credit] tells when bytes of what it counts are released, before they are counted; [None] tells nothing. */
internal fun interface CreditTap {
    fun released(bytes: Long)

    companion object {
        val None: CreditTap = CreditTap { }
    }
}

/** The recording lane's offer has no bytes to keep outside an offer. */
internal class NoOfferToKeep : IllegalStateException()

/** The recording lane's outlet is asked for room outside a turn. */
internal class NoTurnToWrite : IllegalStateException()
