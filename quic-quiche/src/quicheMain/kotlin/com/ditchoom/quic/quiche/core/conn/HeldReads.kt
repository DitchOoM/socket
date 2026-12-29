@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.io.loop.Queue
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamId
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** How the peer's side of a held stream stood at the end: still open, finished by its FIN, or reset with a code. */
internal sealed interface HeldEnd {
    data object Open : HeldEnd

    data object Finished : HeldEnd

    class Reset(
        val code: QuicAppErrorCode,
    ) : HeldEnd
}

/** What a read after the end that needs some bytes in one piece is lent. */
internal sealed interface HeldLend {
    /** Bytes are held, but fewer in one piece than the read needs. */
    data object Short : HeldLend
}

/** What a read after the end takes for its stream. */
internal sealed interface HeldTake : HeldLend {
    /** Received bytes no read had returned; the memory is the caller's from here on. */
    class Bytes(
        val buffer: PlatformBuffer,
    ) : HeldTake

    /** Another read has the next bytes. */
    data object Busy : HeldTake

    /** The peer's FIN, or a stream that was already spent at the end. */
    data object Finished : HeldTake

    /** The peer reset the stream with [code]. */
    class Reset(
        val code: QuicAppErrorCode,
    ) : HeldTake

    /** Nothing more: the stream was open at the end and its peer had not finished it, so the read meets the close. */
    data object Closed : HeldTake
}

/** Whether a stream still owes its reader something after the end. */
internal enum class Owed { Yes, No }

/**
 * What one stream had received and no read had returned when its connection ended, read out of quiche at the end so the
 * reads after it get it (RFC 9000 §10.2 ends the connection, not what it delivered). Nobody has to give it back ([Rested]);
 * what a read gets is memory of [factory], the read's to free.
 *
 * One read at a time has the next piece, which [turn] says: which piece is next, and whether a read has it. A read either
 * [lend]s from it and says with [back] what it left, or [take]s all of it for good.
 */
@Queue
internal class HeldStream(
    private val pieces: List<Rested>,
    private val end: HeldEnd,
    private val factory: BufferFactory,
) {
    /**
     * The next piece's index, counted in [PIECE]s; the one after the last is the terminal's, and the one after that says it was taken. With it, [OUT]
     * while a read has the piece, and [LET_GO] once the caller let the stream go.
     */
    private val turn = AtomicInt(0)

    /** The next bytes, [need] of them at least, until [back]. */
    fun lend(need: Int): HeldLend =
        claimed { piece, _ ->
            if (piece.remaining < need) HeldLend.Short else HeldTake.Bytes(piece.lend(need, factory))
        }

    /** The next piece, the caller's for good. */
    fun take(): HeldTake {
        val taken =
            claimed { piece, now ->
                HeldTake.Bytes(piece.lend(piece.remaining, factory)).also { turn.compareAndSet(now or OUT, now + PIECE).let { } }
            }
        return when (taken) {
            is HeldTake -> taken
            is HeldLend.Short -> HeldTake.Closed
        }
    }

    /** What [use] makes of the next piece once it is this caller's; it is the next read's again when [use] made nothing of it. */
    private inline fun claimed(use: (Rested, Int) -> HeldLend): HeldLend {
        while (true) {
            val now = turn.load()
            if (now and LET_GO != 0) return terminal()
            if (now and OUT != 0) return HeldTake.Busy
            val index = now / PIECE
            if (index >= pieces.size) {
                if (index == pieces.size) turn.compareAndSet(now, now + PIECE).let { }
                return terminal()
            }
            if (!turn.compareAndSet(now, now or OUT)) continue
            var used: HeldLend = HeldLend.Short
            try {
                used = use(pieces[index], now)
                return used
            } finally {
                if (used === HeldLend.Short) turn.compareAndSet(now or OUT, now).let { }
            }
        }
    }

    /** The read that was lent the next bytes left the last [left] of them: they are the next read's. */
    fun back(left: Int) {
        val now = turn.load()
        if (now and LET_GO != 0 || now and OUT == 0) return
        val index = now / PIECE
        val piece = pieces[index]
        piece.back(left)
        if (piece.remaining == 0 && index + 1 < pieces.size) pieces[index + 1].follows(piece)
        val free = now and OUT.inv()
        turn.compareAndSet(now, if (piece.remaining == 0) free + PIECE else free).let { }
    }

    private fun terminal(): HeldTake =
        when (end) {
            is HeldEnd.Open -> HeldTake.Closed
            is HeldEnd.Finished -> HeldTake.Finished
            is HeldEnd.Reset -> HeldTake.Reset(end.code)
        }

    /** Whether a read is still owed bytes, a FIN or a reset; an open stream with no bytes left owes only the close. */
    fun owed(): Owed {
        val now = turn.load()
        if (now and LET_GO != 0) return Owed.No
        val at = now / PIECE
        return when {
            at < pieces.size -> Owed.Yes
            at > pieces.size || end is HeldEnd.Open -> Owed.No
            else -> Owed.Yes
        }
    }

    /** How many bytes no read took, read once the connection ended. */
    fun remaining(): Long {
        val now = turn.load()
        var total = 0L
        if (now and LET_GO == 0) for (index in now / PIECE until pieces.size) total += pieces[index].remaining
        return total
    }

    /** The caller let the stream go: no read gets anything of it any more. */
    fun free() = turn.store(LET_GO)

    private companion object {
        const val OUT = 1
        const val LET_GO = 2
        const val PIECE = 4
    }
}

/**
 * What a connection held for its readers when it ended, by stream, and what a read of each stream still [live] then
 * takes when nothing was held for it: the close for a receiving side still open, else the end that side already had,
 * its FIN or its reset, as before the end. A stream already spent reads its end. The [datagrams] it had received and
 * no receive had taken go to the datagram receives after the end. Built once inside at the end, immutable after; any
 * thread reads it.
 */
internal class HeldReads(
    private val held: Map<Long, HeldStream>,
    private val live: Map<Long, HeldTake>,
    val datagrams: HeldDatagrams = HeldDatagrams.None,
    /** The streams whose send side still owed the peer something when the connection ended. */
    val undelivered: UndeliveredAtEnd = UndeliveredAtEnd.NotRead,
) {
    /** How many streams still owe their reader something, and how many bytes they hold for it: for the end's fact. */
    fun unread(): Unread {
        var bytes = 0L
        var streams = 0L
        for (one in held.values) {
            if (one.owed() == Owed.Yes) {
                streams++
                bytes += one.remaining()
            }
        }
        return Unread(streams, bytes, datagrams.left().toLong())
    }

    /** [unread], as what it takes of memory. */
    fun leftUnread(): LeftUnread {
        val now = unread()
        val pieces = now.streams + now.messages
        return if (pieces == 0L) LeftUnread.Nothing else LeftUnread.Held(now.bytes + datagrams.bytesLeft() + pieces * LeftUnread.PIECE)
    }

    /** The streams that still owe their reader something. */
    fun owing(): Set<QuicStreamId> = held.filterValues { it.owed() == Owed.Yes }.keys.mapTo(HashSet()) { QuicStreamId(it) }

    /** A read of [stream] is lent the next bytes, [need] of them at least, until [back]. */
    fun lend(
        stream: QuicStreamId,
        need: Int,
    ): HeldLend = held.getOrElse(stream.id) { return spent(stream) }.lend(need)

    private fun spent(stream: QuicStreamId): HeldTake = live.getOrElse(stream.id) { HeldTake.Finished }

    /** A read left the last [left] bytes of what it was lent of [stream]. */
    fun back(
        stream: QuicStreamId,
        left: Int,
    ): Unit = held.getOrElse(stream.id) { return }.back(left)

    fun owed(stream: QuicStreamId): Owed = held.getOrElse(stream.id) { return Owed.No }.owed()

    fun free(stream: QuicStreamId): Unit = held.getOrElse(stream.id) { return }.free()

    /** The caller is done with the connection: a read or receive after this meets the close. */
    fun freeAll() {
        held.values.forEach { it.free() }
        datagrams.freeAll()
    }
}

/** What an ended connection still held for reads that had not come: [streams] streams with [bytes] bytes, and [messages] messages. */
internal class Unread(
    val streams: Long,
    val bytes: Long,
    val messages: Long,
)

/** What a connection holds for reads after its end. */
internal sealed interface LeftUnread {
    data object Nothing : LeftUnread

    /** Streams or messages nobody read, in [bytes] of memory. */
    class Held(
        val bytes: Long,
    ) : LeftUnread

    companion object {
        /** What a stream or a message takes beside its bytes. */
        const val PIECE = 256L
    }
}
