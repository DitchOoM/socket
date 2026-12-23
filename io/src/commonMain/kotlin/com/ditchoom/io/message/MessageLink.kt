@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.io.message

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.io.ByteLink
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.Portion
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo

/**
 * One dialed link as the pump drives it, with message boundaries: the sibling of [ByteLink] for a carrier whose reads end at the end of a
 * message (a WebSocket, a reliable data channel). A machine that needs boundaries asks for this type, so driving it over a [ByteLink],
 * which has none, does not compile; bytes become messages only through an explicit framer. [asBytes] is the other way, dropping the
 * boundaries, for a protocol whose own framing does not align with the carrier's (MQTT over WebSocket).
 *
 * The message kind is a fact of the link ([info]), fixed for it: a machine uses one kind. The per-message kind belongs to the app
 * types ([MessageIn], [MessageOut]).
 *
 * Calls are the pump's, as for [ByteLink]: [read] from one coroutine and [write]/[finish] from another, one at a time each.
 */
@InternalIoApi
interface MessageLink {
    /** What this link offers its session. */
    val info: LinkInfo

    /**
     * Reads the next piece of the message under way (or the first of the next) into [into], at least one byte of room unless the piece is
     * empty, and tells [to] exactly once.
     */
    suspend fun read(
        into: WriteBuffer,
        to: MessageReads,
    )

    /**
     * Writes every remaining byte of [segments] as the next piece of the message under way, the last of it when [boundary] is
     * [Boundary.End], then tells [to] once. The segments are the caller's only until [to] is told.
     */
    suspend fun write(
        segments: List<ReadBuffer>,
        boundary: Boundary,
        to: LinkWrites,
    )

    /** Ends our direction after everything written (the carrier's close where it has no half-close). Tells [to] once. */
    suspend fun finish(to: LinkWrites)

    /** The machine reads no more: tells the peer with [code] where the link can. Never suspends. */
    fun stop(code: EndCode)

    /** The machine tore the link down with [code]: reset where the link can, else close. */
    suspend fun abort(code: EndCode)

    /** Releases the link. Called once, last; a read or write still waiting ends. */
    suspend fun close()
}

/** Where a [MessageLink.read] reports. Exactly one call per read. */
@InternalIoApi
interface MessageReads {
    /** [count] bytes were written into the buffer: one piece of a message, [boundary] saying whether it was the last. */
    fun piece(
        count: Int,
        boundary: Boundary,
    )

    /** The peer finished its direction. */
    fun finished()

    /** The link ended as [end] says. */
    fun ended(end: End)
}

/**
 * This link as bytes, boundaries dropped: reads pass each piece's bytes on, and each write (one [Portion]) goes out as one whole
 * message, so what is larger spans several: the protocol's own framing says where its packets end. The view shares the link: use one of the two.
 */
@InternalIoApi
fun MessageLink.asBytes(): ByteLink = MessageLinkBytes(this)

private class MessageLinkBytes(
    private val link: MessageLink,
) : ByteLink {
    // One per link, as a link has one read at a time: a read allocates nothing.
    private val reads = Forwarding()

    override val info: LinkInfo get() = link.info

    override suspend fun read(
        into: WriteBuffer,
        to: LinkReads,
    ) {
        reads.to = to
        link.read(into, reads)
    }

    override suspend fun write(
        portion: Portion,
        to: LinkWrites,
    ) = link.write(portion.segments, Boundary.End, to)

    override suspend fun finish(to: LinkWrites) = link.finish(to)

    override fun stop(code: EndCode) = link.stop(code)

    override suspend fun abort(code: EndCode) = link.abort(code)

    override suspend fun close() = link.close()

    private class Forwarding : MessageReads {
        lateinit var to: LinkReads

        override fun piece(
            count: Int,
            boundary: Boundary,
        ) = to.bytes(count)

        override fun finished() = to.finished()

        override fun ended(end: End) = to.ended(end)
    }
}
