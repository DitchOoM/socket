@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, EngineApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.NamedFields
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.Trailers
import com.ditchoom.http.copy
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ReceiveStream
import com.ditchoom.io.Renewal
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.keptMemory
import com.ditchoom.io.pipe.LookWait
import com.ditchoom.io.pipe.PieceInbox
import com.ditchoom.io.pipe.ReadTurns
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.TransferProgress
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference

/**
 * The content of a response lent to its caller's block: the connection's own pieces, in the memory they arrived in, given back as the
 * reads go past them. A piece held is one the connection has not got back, so a slow block holds the server back (HTTP/2: the stream's
 * window; HTTP/1.1: the link's held bound). A content the client asked to have packed is unpacked as the block reads ([ContentSource]);
 * its lengths and its progress are the wire's. The lane [begins], [deliver]s and [ended]s; the block reads, and always [leave]s.
 *
 * An exchange has one and [renew]s it for each call.
 */
internal open class LentContent(
    memory: BufferFactory,
    clock: Clock,
    inflaters: Inflaters = Inflaters(memory),
) : ReceiveStream {
    private val inbox = PieceInbox(clock, LookWait())
    private val source = ContentSource(inbox, inflaters)

    private val reads = ChunkedReads(source, memory = memory, clock = clock)
    final override val readPolicy: Deadline get() = Deadline.UntilClosed
    final override val scopedReads: ScopedReads get() = reads

    /** Where a call's 2xx goes when it goes here. */
    val delivery = Delivery.ToBlock(this)

    // Written on the lane before the end is published.
    private var trailing: Trailers = Trailers.None

    /** Whether a response's content began to go here: until then nothing of it is the lane's. */
    @Volatile
    private var state: State = State.Clean

    private sealed interface State {
        object Clean : State

        object Begun : State

        /** The lane has said [last], and tells the block next. */
        object Ending : State
    }

    private lateinit var last: End

    /** How many bytes came, and with [OVER] the end too. */
    private val arrived = AtomicLong(0)

    /** The declared length; [UNDECLARED] when the response does not say its length. */
    private val declared = AtomicLong(UNDECLARED)
    private val counting = AtomicReference<CallMeter>(CallMeter.Off)
    private val reporting = AtomicInt(0)

    // ── the lane ─────────────────────────────────────────────────────────────────────────────────────────────────

    /** With the head: the content comes here from now on, [packing]. */
    fun begins(packing: Packing = Packing.None) {
        source.begins(packing)
        state = State.Begun
    }

    /** Before the block has the content: [turns] is told when a read of it waits for the server. */
    fun tells(turns: ReadTurns) {
        inbox.turns = turns
    }

    /** The content is [length] bytes. */
    fun expects(length: ByteCount) = declared.store(length.inWholeBytes)

    fun deliver(piece: ByteSegments) {
        // Only the lane writes it.
        arrived.store(arrived.load() + piece.size.inWholeBytes)
        inbox.deliver(piece)
        if (counting.load() !== CallMeter.Off) report()
    }

    fun trailers(fields: Fields) {
        if (fields.size == 0) return
        // Garbage-collected memory: the block may be gone by now, and then nobody would give anything else back.
        val copy = FieldList(keptMemory())
        for (i in 0 until fields.size) copy.addBinary(fields.name(i), fields.value(i))
        trailing = Trailers.Received(copy)
    }

    /** The last the lane says of a content. */
    fun ended(end: End) {
        // The counters first: once the end is told, the caller may be on its next call. It is said here before they are looked at, and who
        // makes them looks here after: one of the two sees the other.
        last = end
        state = State.Ending
        val counted = counting.load()
        if (counted !== CallMeter.Off) {
            report()
            counted.over(end)
        }
        inbox.ended(end)
    }

    // ── the block ────────────────────────────────────────────────────────────────────────────────────────────────

    /** Whether a piece came that no read has taken yet, its reader being on its way to it. Any thread. */
    fun holdsPieces(): Boolean = inbox.holdsPieces()

    /** Whether the content is over, read or not. */
    val isOver: Boolean get() = inbox.peer() is PieceInbox.Peer.Over

    /** Whether so little is still to come that it is cheaper to read on than to open another connection: at most [LEFTOVER] declared bytes. */
    fun isNearlyOver(): Boolean {
        val all = declared.load()
        return all != UNDECLARED && all - arrived.load() in 0..LEFTOVER
    }

    /** What a read was told of the content's end; open until a read returned it. */
    val seen: PieceInbox.Peer get() = source.end

    /** How many unpacked bytes the block was given, of a content that came packed. */
    val unpacked: Long get() = source.unpacked

    /** [Trailers.NotReached] until a read returned the end of the content. */
    fun trailers(): Trailers = if (source.isPastContent()) trailing else Trailers.NotReached

    /** The counters of a content nobody was tracking, made when the block first asks: they begin with what came already. */
    fun progress(): TransferProgress {
        val now = counting.load()
        if (now !== CallMeter.Off) return now.download
        val made = CallMeter()
        val all = declared.load()
        if (all != UNDECLARED) made.downloads(all.bytes)
        // Two that ask at once get the same one: the lane counts for one alone.
        if (!counting.compareAndSet(now, made)) return counting.load().download
        report()
        // The end may have come before the lane could see that somebody counts.
        if (state === State.Ending) made.over(last)
        return made.download
    }

    // The lane as bytes come, and the block when it first asks: whoever has the turn counts for both, and looks again before it goes.
    private fun report() {
        val counted = counting.load()
        while (reporting.compareAndSet(0, 1)) {
            val all = arrived.load()
            counted.receivedUpTo(all)
            reporting.store(0)
            if (arrived.load() == all) return
        }
    }

    /** The block is over: what it left unread goes back to the connection now, and what still arrives as it comes. */
    fun leave() {
        // Whose turn it is in the next call is not a late read's to say; one that waits with a bound of its own ends now.
        inbox.turns = ReadTurns.Untold
        inbox.leave()
        inbox.arrived.raise()
        // The piece a read stopped in is the reads' own.
        reads.leave()
        reads.close()
    }

    /**
     * Ready for another call, unless the lane may still say something of the last one or a read of it has its turn: a block may return while a
     * coroutine it does not wait for reads. What comes next is not that read's, so this content is then used no more. A read that has no turn
     * yet is its [LentResponse]'s to refuse.
     */
    fun renew(): Renewal {
        if (state !== State.Clean && !isOver) return Renewal.InUse
        return reads.renew { rest ->
            inbox.renew(rest)
            source.renew(rest)
            trailing = Trailers.None
            state = State.Clean
            arrived.store(0)
            declared.store(UNDECLARED)
            counting.store(CallMeter.Off)
        }
    }

    private companion object {
        const val UNDECLARED = -1L

        /** The same bound as for a redirect's text: about what one more round trip brings. */
        const val LEFTOVER = 16_384L
    }
}

/** An [exchange]'s [LentContent]: what each [LentResponse] knows its exchange by, for as long as either lasts. */
internal class ExchangeContent(
    val exchange: Exchange,
    memory: BufferFactory,
    clock: Clock,
    inflaters: Inflaters,
) : LentContent(memory, clock, inflaters) {
    /**
     * The head made for the block that has the content, once it looked. Made inside its lending, so a late one is in no content that is used
     * again: here, not in the response, which is made for each call.
     */
    @Volatile
    var shown: Shown = Shown.NotYet
}

/** The head of a response as its block sees it: the fields are copied out of the connection's memory when they are first asked for. */
internal class LentHead(
    private val itsStatus: Status,
    private val itsVersion: HttpVersion,
    private val kept: HeadKept,
    private val packing: Packing,
    private val response: LentResponse,
) : Shown,
    ReceivedHead {
    private var copied: Copied = Copied.NotYet

    override val status: Status
        get() {
            response.ensureLends()
            return itsStatus
        }
    override val version: HttpVersion
        get() {
            response.ensureLends()
            return itsVersion
        }

    private sealed interface Copied {
        object NotYet : Copied

        class Of(
            val list: FieldList,
        ) : Copied,
            NamedFields {
            override val size: Int get() = list.size

            override fun name(index: Int): FieldName = list.name(index)

            override fun value(index: Int): ReadBuffer = list.value(index)

            override fun nameIs(
                index: Int,
                name: FieldName,
            ): Boolean = list.name(index).text.equals(name.text, ignoreCase = true)
        }
    }

    private fun held(): Copied.Of {
        response.ensureLends()
        val now = copied
        if (now is Copied.Of) return now
        return Copied.Of(response.ofCall { kept.toFields(packing) }).also { copied = it }
    }

    override val fields: NamedFields get() = held()

    override fun toHead(factory: BufferFactory): ResponseHead = ResponseHead(status, version, held().list).copy(factory)

    override fun toString(): String = "ReceivedHead($itsVersion $itsStatus)"
}
