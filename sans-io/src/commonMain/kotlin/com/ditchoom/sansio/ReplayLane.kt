@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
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

    abstract fun closeAsked(
        within: Duration,
        code: EndCode,
    )

    abstract fun dialAnswered(
        end: Failure,
        now: Nanos,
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

        override fun closeAsked(
            within: Duration,
            code: EndCode,
        ) = Unit

        override fun dialAnswered(
            end: Failure,
            now: Nanos,
        ) = Unit
    }
}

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
        on.keep(outlet.ended(at, next))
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
        val call =
            if (op is Describes) {
                val builder = CallBuilder(on.memory, on)
                op.describe(builder)
                builder.build()
            } else {
                CallParts.None
            }
        on.keep(Submitted(at, seq, call))
    }

    override fun abandoned(
        seq: Long,
        settle: Settle,
    ) = on.keep(Abandoned(at, seq, settle))

    override fun closeAsked(
        within: Duration,
        code: EndCode,
    ) = on.keep(CloseAsked(at, within, code))

    override fun dialAnswered(
        end: Failure,
        now: Nanos,
    ) = on.keep(DialAnswered(at, now, end))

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

    /** The machine's outlet: the pump's, with what the machine asked and what it wrote summed up. */
    private inner class KeepingOutlet : Outlet {
        private var over: Outlet = NoOutlet
        private val written = ArrayList<WriteBuffer>(1)
        private var from = 0
        private var cuts = 0
        private var links = 0
        private var cutHash = 0L

        fun begin(out: Outlet) {
            over = out
            written.clear()
            cuts = 0
            links = 0
            cutHash = 0L
        }

        override fun buffer(): WriteBuffer {
            val buffer = over.buffer()
            if (written.isEmpty()) {
                written.add(buffer)
                from = buffer.position()
                on.keep(RoomGiven(at, buffer.remaining()))
            }
            return buffer
        }

        override fun cut(mark: Mark) {
            val place = if (written.isEmpty()) from else written[0].position()
            cutHash = mix(mix(cutHash, (place - from).toLong()), mark.raw.toLong())
            cuts++
            over.cut(mark)
        }

        override fun link(
            body: ByteSegments,
            mark: Mark,
        ): Put {
            val size = body.size.inWholeBytes
            val put = over.link(body, mark)
            val taken = put == Put.Taken
            links++
            if (taken) cutHash = mix(mix(cutHash, size), mark.raw.toLong())
            on.keep(LinkAnswered(at, size, put))
            return put
        }

        fun ended(
            at: Where.Session,
            next: Next,
        ): FlushEnded {
            var wrote = 0
            var hash = cutHash
            if (written.isNotEmpty()) {
                val buffer = written[0]
                val to = buffer.position()
                wrote = to - from
                // Only a buffer that can be read back is summed; the length and the cuts are kept for any.
                if (wrote > 0 && buffer is ReadBuffer) for (i in from until to) hash = mix(hash, buffer[i].toLong())
            }
            return FlushEnded(at, wrote, cuts, links, hash, next)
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

        /** What an arrival of no new bytes holds: no segments (handle 0 is never a real one, and a size of 0 never reads or closes it). */
        val EMPTY: ByteSegments = byteSegmentsOf(0L)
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
