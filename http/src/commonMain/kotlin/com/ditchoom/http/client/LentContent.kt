@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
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
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.keptMemory
import com.ditchoom.io.pipe.PieceInbox
import com.ditchoom.io.pipe.PieceSource
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import kotlin.concurrent.atomics.AtomicLong

/**
 * The content of one response lent to its caller's block: the connection's own pieces, in the memory they arrived in, given back as the
 * reads go past them. A piece held is one the connection has not got back, so a slow block holds the server back (HTTP/2: the stream's
 * window; HTTP/1.1: the link's held bound). The lane [deliver]s and [ended]s; the block reads.
 */
internal class LentContent(
    memory: BufferFactory,
    clock: Clock,
) : ReceiveStream {
    private val inbox = PieceInbox()
    private val source = PieceSource(inbox)

    override val readPolicy: Deadline get() = Deadline.UntilClosed
    override val scopedReads: ScopedReads = ChunkedReads(source, memory = memory, clock = clock)

    // Written on the lane before the end is published.
    private var trailing: Trailers = Trailers.None

    /** How many bytes of a declared length have not come yet; [UNDECLARED] when the response does not say its length. */
    private val left = AtomicLong(UNDECLARED)

    /** The lane, with the head: the content is [length] bytes. */
    fun expects(length: ByteCount) = left.store(length.inWholeBytes)

    fun deliver(piece: ByteSegments) {
        val expected = left.load()
        if (expected != UNDECLARED) left.store(expected - piece.size.inWholeBytes)
        inbox.deliver(piece)
    }

    /** Whether so little is still to come that it is cheaper to read on than to open another connection: at most [LEFTOVER] declared bytes. */
    fun isNearlyOver(): Boolean = left.load() in 0..LEFTOVER

    fun trailers(fields: Fields) {
        if (fields.size == 0) return
        // Garbage-collected memory: the block may be gone by now, and then nobody would give anything else back.
        val copy = FieldList(keptMemory())
        for (i in 0 until fields.size) copy.addBinary(fields.name(i), fields.value(i))
        trailing = Trailers.Received(copy)
    }

    fun ended(end: End) = inbox.ended(end)

    /** Whether the content is over, read or not. */
    val isOver: Boolean get() = inbox.peer() is PieceInbox.Peer.Over

    /** What a read was told of the content's end; open until a read returned it. */
    val seen: PieceInbox.Peer get() = source.endRead()

    /** [Trailers.NotReached] until a read returned the end of the content. */
    fun trailers(): Trailers = if (seen is PieceInbox.Peer.Over) trailing else Trailers.NotReached

    /** The block is over: what it left unread goes back to the connection now, and what still arrives as it comes. */
    fun leave() {
        inbox.leave()
        // The piece a read stopped in is the reads' own.
        scopedReads.close()
    }

    private companion object {
        const val UNDECLARED = -1L

        /** The same bound as for a redirect's text: about what one more round trip brings. */
        const val LEFTOVER = 16_384L
    }
}

/** The head of a response, copied out of the connection's memory into the call's own: lent to the caller's block. */
internal class LentHead(
    override val status: Status,
    override val version: HttpVersion,
    private val held: FieldList,
) : ReceivedHead {
    override val fields: NamedFields =
        object : NamedFields {
            override val size: Int get() = held.size

            override fun name(index: Int): FieldName = held.name(index)

            override fun value(index: Int): ReadBuffer = held.value(index)

            override fun nameIs(
                index: Int,
                name: FieldName,
            ): Boolean = held.name(index).text.equals(name.text, ignoreCase = true)
        }

    override fun toHead(factory: BufferFactory): ResponseHead = ResponseHead(status, version, held).copy(factory)

    override fun toString(): String = "ReceivedHead($version $status, fields=${held.size})"
}
