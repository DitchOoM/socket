@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.io.loop.Queue
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.stream.HeldFor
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
    /** Bytes are held, but fewer than the read needs, and no more come. */
    data object Short : HeldLend
}

/** What a read after the end takes for its stream. */
internal sealed interface HeldTake : HeldLend {
    /** Received bytes no read had returned, in memory that is the caller's from here on. */
    class Bytes(
        val buffer: PlatformBuffer,
    ) : HeldTake

    /** Another read has the next bytes. */
    data object Busy : HeldTake
}

/** How a stream ended for what reads it after the connection's end, once every byte was read. */
internal sealed interface HeldOver : HeldTake {
    /** The peer's FIN, or a stream that was already spent at the end. */
    data object Finished : HeldOver

    /** The peer reset the stream with [code]. */
    class Reset(
        val code: QuicAppErrorCode,
    ) : HeldOver

    /** Nothing more: the stream was open at the end and its peer had not finished it, so the read meets the close. */
    data object Closed : HeldOver
}

/** Whether a stream still owes its reader something after the end. */
internal enum class Owed { Yes, No }

/**
 * What one stream had received and no read had returned when its connection ended, read out of quiche at the end so the
 * reads after it get it (RFC 9000 §10.2 ends the connection, not what it delivered). Nobody has to give it back ([Rested]);
 * what a read gets is memory of [factory], the read's to free.
 *
 * One read at a time has the [bytes], which [turn] says: it is [lend]ed the next of them and says with [back] what it left. A reader that keeps bytes of
 * its own from before the end takes them all behind those ([behind]).
 */
@Queue
internal class HeldStream(
    private val bytes: RestedRun,
    private val end: HeldEnd,
    private val factory: BufferFactory,
    private val heldFor: HeldFor = HeldFor.Reads,
) {
    /**
     * Zero while bytes wait. [OUT] while somebody has them, [DRAINED] once none are left, so what comes next is the end, and [TOLD] once a read was told
     * it; [LET_GO] once the caller let the stream go.
     */
    private val turn = AtomicInt(if (bytes.remaining == 0) DRAINED else 0)

    /** The next bytes, [need] of them at least, until [back]. */
    fun lend(need: Int): HeldLend {
        while (true) {
            val now = turn.load()
            if (now and OUT != 0) return HeldTake.Busy
            if (now != 0) {
                if (now == DRAINED) turn.compareAndSet(DRAINED, TOLD).let { }
                return over()
            }
            if (!turn.compareAndSet(0, OUT)) continue
            var used: HeldLend = HeldLend.Short
            try {
                if (bytes.remaining >= need) used = HeldTake.Bytes(bytes.lend(need, factory))
                return used
            } finally {
                if (used === HeldLend.Short) turn.compareAndSet(OUT, 0).let { }
            }
        }
    }

    /** The read that was lent the next bytes left the last [left] of them: they are the next read's. */
    fun back(left: Int) {
        if (turn.load() != OUT) return
        bytes.back(left)
        settled()
    }

    /** What is left comes behind the bytes [kept], which are of the same stream and before it: they are its reader's from here, and [over] is what follows. */
    fun behind(kept: RestedRun) {
        if (!turn.compareAndSet(0, OUT)) return
        kept.takes(bytes)
        settled()
    }

    private fun settled() {
        turn.compareAndSet(OUT, if (bytes.remaining == 0) DRAINED else 0).let { }
    }

    /** How the stream ended, after its last byte. */
    fun over(): HeldOver =
        when (end) {
            is HeldEnd.Open -> HeldOver.Closed
            is HeldEnd.Finished -> HeldOver.Finished
            is HeldEnd.Reset -> HeldOver.Reset(end.code)
        }

    /** Whether a read is still owed bytes, a FIN or a reset; an open stream with no bytes left owes only the close. */
    fun owed(): Owed =
        when (turn.load()) {
            0, OUT -> Owed.Yes
            DRAINED -> if (end is HeldEnd.Open) Owed.No else Owed.Yes
            else -> Owed.No
        }

    /** How many bytes no read took, read once the connection ended. */
    fun remaining(): Long =
        when (turn.load()) {
            0, OUT -> bytes.remaining.toLong()
            else -> 0L
        }

    /** The caller let the stream go: no read gets anything of it any more. */
    fun free() = turn.store(LET_GO)

    /** The caller let the ended connection go, and with it what no reader is called with. */
    fun connectionLetGo() =
        when (heldFor) {
            HeldFor.Reads -> free()
            HeldFor.Receiver -> Unit
        }

    private companion object {
        const val OUT = 1
        const val DRAINED = 2
        const val TOLD = 4
        const val LET_GO = 8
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
    private val live: Map<Long, HeldOver>,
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

    private fun spent(stream: QuicStreamId): HeldOver = live.getOrElse(stream.id) { HeldOver.Finished }

    /** What is held of [stream] comes behind the bytes [kept], which its reader kept from before the end. */
    fun behind(
        stream: QuicStreamId,
        kept: RestedRun,
    ): Unit = held.getOrElse(stream.id) { return }.behind(kept)

    /** How [stream] ended, once every byte of it was read. */
    fun over(stream: QuicStreamId): HeldOver = held.getOrElse(stream.id) { return spent(stream) }.over()

    /** A read left the last [left] bytes of what it was lent of [stream]. */
    fun back(
        stream: QuicStreamId,
        left: Int,
    ): Unit = held.getOrElse(stream.id) { return }.back(left)

    fun owed(stream: QuicStreamId): Owed = held.getOrElse(stream.id) { return Owed.No }.owed()

    fun free(stream: QuicStreamId): Unit = held.getOrElse(stream.id) { return }.free()

    /** The caller is done with the connection: a read or receive after this meets the close. A stream's receiver still hears all of it. */
    fun freeAll() {
        held.values.forEach { it.connectionLetGo() }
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
