@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.compression.CompressionException
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.http.Undecodable
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.pipe.PieceInbox
import com.ditchoom.io.pipe.PieceSource
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlinx.coroutines.yield
import kotlin.concurrent.Volatile
import kotlin.time.Duration

/**
 * What a block's reads of a content take their bytes from: the connection's pieces as they are, or, for a content that came packed, what they
 * unpack to. Packed bytes are unpacked by the reader and only as it asks: a step at a time, the next one when all of the last was read, and
 * a piece goes back to the connection when its last byte was unpacked. So a slow reader still holds the server back, and a small content that
 * unpacks to a huge one is never more than a step ahead, whose size the client's [UnpackedRoom] bounds.
 *
 * A server can send packed bytes that say nothing for as long as it likes, or a few that become a great deal. After [UnpackTurn.PAUSE] of the first, or
 * [UnpackTurn.OUTPUT] of the second, a read waits its turn, where a cancel and its deadline count; after [NOTHING] without one byte between them the
 * content is over. The rule: between two turns a bounded amount of input AND of output.
 *
 * One reader at a time, as for every [ChunkReads]; [begins] is the lane's, before that reader has the content.
 */
internal class ContentSource(
    private val inbox: PieceInbox,
    private val inflaters: Inflaters,
) : ChunkReads {
    private val pieces = PieceSource(inbox)
    private var packing: Packing = Packing.None

    /** Unpacked and not read yet, oldest first. */
    private val ready = ArrayDeque<ReadBuffer>()
    private var inflating: InflaterSlot = InflaterSlot.Empty

    /** The piece being unpacked. */
    private var packed: ReadBuffer = ReadBuffer.EMPTY_BUFFER

    /** What of [Inflaters.room] is taken for what is [ready], and for the chunk the reads have of it. */
    private var taken = 0

    /** Packed bytes unpacked since the reads last waited, less what came of them. */
    private var unpaid = 0

    /** Unpacked bytes made since the reads last waited: a bomb is paid for by nothing, as its input is small. */
    private var made = 0

    /** Packed bytes unpacked since the last that became anything. */
    private var forNothing = 0

    /** Whether [packed] is one of the connection's, which it waits for: its lane asks. */
    @Volatile
    private var holding: Holding = Holding.Nothing

    private sealed interface Holding {
        object Nothing : Holding

        object APiece : Holding
    }

    /** How the unpacked content ends, once that is known: read after what is [ready]. */
    private var ending: PieceInbox.Peer = PieceInbox.Peer.Open
    private var told: PieceInbox.Peer = PieceInbox.Peer.Open
    private val take: (ReadBuffer) -> Unit = { chunk -> if (chunk.hasRemaining()) ready.addLast(chunk) else chunk.freeIfNeeded() }

    /** How many unpacked bytes the reads were given. */
    var unpacked = 0L
        private set

    /** The content comes [packing]. */
    fun begins(packing: Packing) {
        this.packing = packing
    }

    /** Whether the connection waits for something that came to be read. */
    fun holdsUnread(): Boolean = inbox.holdsPieces() || holding === Holding.APiece

    /** The end once a read returned it: of the content, not of the packed bytes. */
    val end: PieceInbox.Peer get() = if (packing === Packing.None) pieces.endRead() else told

    /** Whether the reads came to the end of what the connection brought: what followed the content is there. */
    fun isPastContent(): Boolean = end is PieceInbox.Peer.Over && pieces.endRead() is PieceInbox.Peer.Over

    override fun now(): Any = if (packing === Packing.None) pieces.now() else unpackedNow()

    override suspend fun next(deadline: Duration): Any = if (packing === Packing.None) pieces.next(deadline) else unpackedNext(deadline)

    override fun giveBack(bytes: ReadBuffer) = if (packing === Packing.None) pieces.giveBack(bytes) else bytes.freeIfNeeded()

    override fun handOver(bytes: ReadBuffer) = if (packing === Packing.None) pieces.handOver(bytes) else super.handOver(bytes)

    private fun unpackedNow(): Any {
        while (true) {
            val chunk = ready.removeFirstOrNull()
            if (chunk != null) {
                unpacked += chunk.remaining()
                return chunk
            }
            leaveRoom()
            if (ending is PieceInbox.Peer.Over || unpaid >= UnpackTurn.PAUSE) return NotNow
            if (packed.hasRemaining()) {
                step()
                continue
            }
            val piece = pieces.now()
            if (piece !is ReadBuffer) return piece
            hold(piece)
        }
    }

    private suspend fun unpackedNext(deadline: Duration): Any {
        val got = unpackedNow()
        if (got !== NotNow) return got
        val over = ending
        if (over is PieceInbox.Peer.Over) {
            told = over
            return over.end
        }
        if (unpaid >= UnpackTurn.PAUSE) {
            unpaid = 0
            made = 0
            if (deadline <= Duration.ZERO) return DeadlinePassed(0)
            yield()
            return NotNow
        }
        val piece = pieces.next(deadline)
        when (piece) {
            is ReadBuffer -> hold(piece)
            is End -> ended(piece)
            // Nothing yet, or the deadline passed.
            else -> return piece
        }
        return NotNow
    }

    private fun hold(piece: ReadBuffer) {
        packed = piece
        holding = Holding.APiece
    }

    private fun letGo() {
        val piece = packed
        if (holding === Holding.Nothing) return
        packed = ReadBuffer.EMPTY_BUFFER
        pieces.giveBack(piece)
        holding = Holding.Nothing
        if (!inbox.holdsPieces()) inbox.emptied()
    }

    private fun step() {
        val from = packed.position()
        val room = inflaters.room
        taken = room.take()
        unpacking { it.step(packed, UnpackedRoom.sliceFor(maxOf(taken, UnpackedRoom.LEAST)), take) }
        // A damaged content let its piece go.
        val read = if (holding === Holding.Nothing) 0 else packed.position() - from
        var came = 0
        var held = 0
        for (i in ready.indices) {
            val size = ready[i].remaining()
            came += size
            held += maxOf(size, Inflater.CHUNK_BYTES)
        }
        room.giveBack(taken - held)
        taken = minOf(taken, held)
        unpaid = maxOf(0, unpaid + read - came)
        made += came
        if (made >= UnpackTurn.OUTPUT) unpaid = UnpackTurn.PAUSE
        forNothing = if (came > 0) 0 else forNothing + read
        if (forNothing >= NOTHING) return broken(End.Overrun(Limit.HeldBytes, NOTHING.toLong()))
        if (!packed.hasRemaining()) letGo()
    }

    private fun leaveRoom() {
        inflaters.room.giveBack(taken)
        taken = 0
    }

    /** The connection's pieces are over with [end]. */
    private fun ended(end: End) {
        ending = PieceInbox.Peer.Over(end)
        // No byte at all is an empty content; a content that was cut has the cut to tell.
        if (end === End.PeerFinished && inflating is Inflater) unpacking { it.finish(take) }
        rest()
    }

    private inline fun unpacking(work: (Inflater) -> Unit) {
        val now = inflating
        val inflater = if (now is Inflater) now else inflaters.take().also { inflating = it }
        try {
            work(inflater)
        } catch (refused: CompressionException) {
            broken(End.Lost(LossKind.MessageBoundary, LossCause.Failed(Undecodable.Corrupt(refused, Evidence.None))))
        }
    }

    /** The content cannot be read on, for [why]: nothing after this is. */
    private fun broken(why: End) {
        ending = PieceInbox.Peer.Over(why)
        letGo()
        rest()
    }

    private fun rest() {
        val used = inflating
        inflating = InflaterSlot.Empty
        if (used is Inflater) inflaters.giveBack(used)
    }

    override fun left() {
        while (true) (ready.removeFirstOrNull() ?: break).freeIfNeeded()
        leaveRoom()
        letGo()
        rest()
        pieces.left()
    }

    /** For another content: everything lent was given back, and the inbox is renewed. */
    fun renew() {
        packing = Packing.None
        ending = PieceInbox.Peer.Open
        told = PieceInbox.Peer.Open
        unpacked = 0
        unpaid = 0
        made = 0
        forNothing = 0
        pieces.renew()
    }

    private companion object {
        /** Far more than a compressor writes between two bytes of content. */
        const val NOTHING = 1024 * 1024
    }
}
