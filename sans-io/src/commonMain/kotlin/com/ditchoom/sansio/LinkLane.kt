@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.outcome.Failure

/**
 * What keeps the inputs of one link of a session: the pump of that link calls it, and nobody else, so two links that are open
 * at once share nothing here but the recorder. [Off] (the default) keeps nothing.
 */
internal abstract class LinkLane {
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

    object Off : LinkLane() {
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
    }
}

/** Keeps what the link numbered [link] of the session [at] was given in the recorder of [on]. Never changes what the machine is offered. */
internal class KeepingLink(
    private val on: Replaying.On,
    private val at: Where.Session,
    private val link: LinkNumber,
) : LinkLane() {
    /** What the machine left unread of the last offer: the front of the next one. */
    private var leftover = 0
    private val inlet = KeepingInlet()
    private val outlet = KeepingOutlet()

    /** The number the next credit is known by: the lane holds no credit, so it holds none after the machine lets one go. */
    private var credited = 0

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
        inlet.offeredFrom = bytes.position()
        inlet.offered = remaining
        val want = machine.onBytes(inlet, mark, now)
        leftover = input.bytes.remaining()
        var behind = unread.sumOf { it.fact.size }
        while (unread.isNotEmpty() && behind - unread[0].fact.size >= leftover) behind -= unread.removeAt(0).fact.size
        on.keep(Wanted(at, link, want))
        return want
    }

    /** The arrivals whose bytes the machine may still be reading, oldest first: a secret can begin in one and end in another. */
    private val unread = ArrayList<Fresh>(1)

    private class Fresh(
        val fact: Arrived,
        val chunk: PlatformBuffer,
    )

    private fun recordArrived(
        src: ReadBuffer,
        kept: Int,
        size: Int,
        mark: Mark,
        now: Nanos,
    ) {
        if (size == 0) {
            on.keep(Arrived(at, link, now, mark, kept, EMPTY, 0))
            return
        }
        if (!on.recorder.admits(size)) {
            // The budget is spent: nothing is copied, and the recording says it was cut here.
            on.recorder.refuse(on.clock.now())
            return
        }
        val chunk = on.memory.allocate(size.bytes)
        chunk.write(src, src.position() + kept, size)
        chunk.resetForRead()
        val fact = Arrived(at, link, now, mark, kept, byteSegmentsOfChunk(chunk), size)
        on.keep(fact)
        unread.add(Fresh(fact, chunk))
    }

    override fun flush(
        machine: Machine,
        out: Outlet,
        now: Nanos,
    ): Next {
        on.keep(FlushBegan(at, link, now))
        outlet.begin(out)
        val next = machine.onFlush(outlet, now)
        outlet.finish(next)
        return next
    }

    override fun ended(
        end: Failure,
        now: Nanos,
    ) {
        on.keep(LinkEnded(at, link, now, end))
    }

    /**
     * The number [credit] is known by on this link, in the order the machine made them; its releases are kept from now on. One that an
     * earlier link of the session numbered stays that link's.
     * The number lives in the credit's own tap, so finding it costs one type check however many credits a connection has
     * made, and the lane holds nothing of a credit its machine has let go of.
     */
    internal fun numbered(credit: Credit): Int {
        val known = credit.tap
        if (known is Numbered && known.by.on === on) return known.number
        val number = credited++
        credit.tap = Numbered(this, number)
        return number
    }

    private class Numbered(
        val by: KeepingLink,
        val number: Int,
    ) : CreditTap {
        override fun released(bytes: Long) {
            by.on.keep(Released(by.at, by.link, number, bytes))
        }
    }

    private inner class KeepingInlet : Inlet {
        var over: Inlet = Unset
        var offeredFrom = 0
        var offered = 0

        override fun readSecret(
            from: Int,
            to: Int,
        ) {
            over.readSecret(from, to)
            // The offer is the end of what the unread arrivals hold.
            var at = offeredFrom + offered - unread.sumOf { it.fact.size }
            for (one in unread) {
                val first = maxOf(from, at)
                val end = minOf(to, at + one.fact.size)
                val start = at
                if (first < end) one.fact.changed { for (i in first until end) one.chunk[i - start] = HIDDEN }
                at += one.fact.size
            }
        }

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
            secrets.clear()
        }

        /** Where the buffer holds secrets: from, until, from, until. */
        private val secrets = ArrayList<Int>(0)

        override fun wroteSecret(
            from: Int,
            to: Int,
        ) {
            secrets.add(from)
            secrets.add(to)
            over.wroteSecret(from, to)
        }

        private fun isSecret(at: Int): Boolean {
            for (i in secrets.indices step 2) if (at >= secrets[i] && at < secrets[i + 1]) return true
            return false
        }

        override fun buffer(): WriteBuffer {
            val buffer = over.buffer()
            if (written.isEmpty()) {
                written.add(buffer)
                from = buffer.position()
                mark = from
                on.keep(RoomGiven(at, link, buffer.remaining()))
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
            on.keep(LinkAnswered(at, link, size, put))
            return put
        }

        /** The machine's writes from [mark] to [to] join the stream. */
        private fun seal(to: Int) {
            val buffer = written[0]
            val n = to - mark
            if (n <= 0) return
            // Only a buffer that can be read back is summed or kept; the length and the cuts are kept for any.
            if (buffer is ReadBuffer) {
                for (i in mark until to) hash = mix(hash, (if (secrets.size > 0 && isSecret(i)) HIDDEN else buffer[i]).toLong())
                if (keeps) {
                    val chunk = on.memory.allocate(n.bytes)
                    chunk.write(buffer, mark, n)
                    if (secrets.size > 0) for (i in mark until to) if (isSecret(i)) chunk[i - mark] = HIDDEN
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
            on.keep(FlushEnded(at, link, count.toInt(), cuts, links, hash, next))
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
                on.keep(BytesSent(at, link, EMPTY, 0))
                return
            }
            val chunk = on.memory.allocate(total.bytes)
            for (k in kept) {
                k.forEachRun { chunk.write(it, it.position(), it.remaining()) }
                k.close()
            }
            kept.clear()
            chunk.resetForRead()
            on.keep(BytesSent(at, link, byteSegmentsOfChunk(chunk), total))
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
        /** What a recording has in the place of a byte that is a secret. */
        const val HIDDEN = 'x'.code.toByte()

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
