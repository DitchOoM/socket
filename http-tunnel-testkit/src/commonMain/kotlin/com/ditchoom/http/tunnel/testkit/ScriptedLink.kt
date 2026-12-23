@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.tunnel.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.io.ByteLink
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.Portion
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.LinkInfo
import kotlinx.coroutines.channels.Channel

/**
 * A [ByteLink] whose far end is a scripted peer: what the peer sends ([peerSends], then one of [peerFinishes], [peerResets],
 * [peerLoses]) is what the session reads, and what the session writes arrives on [clientWrites] for the peer to read. No network,
 * thread or clock: a wait follows the scheduler the test runs on.
 */
public class ScriptedLink : ByteLink {
    /** What the session did on its side of the link. */
    public sealed interface Written {
        /** Bytes the session wrote, copied. */
        @Value
        public class Bytes(
            public val bytes: ReadBuffer,
        ) : Written

        /** The session finished its direction (a FIN). */
        public data object Finished : Written

        /** The session tore the link down. */
        public data object Aborted : Written
    }

    private sealed interface Arrival {
        class Chunk(
            val bytes: ReadBuffer,
        ) : Arrival

        class Ends(
            val how: End,
        ) : Arrival
    }

    private val arrivals = Channel<Arrival>(Channel.UNLIMITED)

    /** Everything the session wrote, in order; closed when the link is. */
    public val clientWrites: Channel<Written> = Channel(Channel.UNLIMITED)

    private var current: ReadBuffer = ReadBuffer.EMPTY_BUFFER
    private var ended: End = NotEnded
    private var writesEnd: End = NotEnded

    override val info: LinkInfo get() = LinkInfo.ByteStream

    /** The peer sends [bytes] (copied: the caller keeps them). */
    public fun peerSends(bytes: ReadBuffer) {
        val copy = BufferFactory.managed().allocate(bytes.remaining().bytes)
        val at = bytes.position()
        copy.write(bytes)
        bytes.position(at)
        copy.resetForRead()
        arrivals.trySend(Arrival.Chunk(copy)).isSuccess
    }

    /** The peer sends [text] as UTF-8. */
    public fun peerSends(text: String) {
        val bytes = BufferFactory.managed().allocate((text.length * MOST_UTF8_PER_CHAR).bytes)
        bytes.writeText(text)
        bytes.resetForRead()
        peerSends(bytes)
    }

    /** The peer finishes in order: the session's reads end [End.PeerFinished]. */
    public fun peerFinishes() {
        arrivals.trySend(Arrival.Ends(End.PeerFinished)).isSuccess
    }

    /** The peer resets: reads and writes end [End.PeerReset]. */
    public fun peerResets() {
        writesEnd = End.PeerReset(EndCode.None)
        arrivals.trySend(Arrival.Ends(End.PeerReset(EndCode.None))).isSuccess
    }

    /** The link is lost for [kind]: reads and writes end [End.Lost]. */
    public fun peerLoses(kind: LossKind) {
        writesEnd = End.Lost(kind)
        arrivals.trySend(Arrival.Ends(End.Lost(kind))).isSuccess
    }

    override suspend fun read(
        into: WriteBuffer,
        to: LinkReads,
    ) {
        if (ended !== NotEnded) return report(ended, to)
        if (!current.hasRemaining()) {
            val taken = arrivals.receiveCatching()
            if (taken.isClosed) return report(End.WeClosed(EndCode.None).also { ended = it }, to)
            when (val step = taken.getOrThrow()) {
                is Arrival.Ends -> return report(step.how.also { ended = it }, to)
                is Arrival.Chunk -> current = step.bytes
            }
        }
        val count = minOf(into.remaining(), current.remaining())
        val limit = current.limit()
        current.setLimit(current.position() + count)
        into.write(current)
        current.setLimit(limit)
        to.bytes(count)
    }

    private fun report(
        end: End,
        to: LinkReads,
    ) = if (end === End.PeerFinished) to.finished() else to.ended(end)

    override suspend fun write(
        portion: Portion,
        to: LinkWrites,
    ) {
        if (writesEnd !== NotEnded) return to.ended(writesEnd)
        for (segment in portion.segments) {
            val copy = BufferFactory.managed().allocate(segment.remaining().bytes)
            copy.write(segment)
            copy.resetForRead()
            clientWrites.trySend(Written.Bytes(copy)).isSuccess
        }
        to.written()
    }

    override suspend fun finish(to: LinkWrites) {
        if (writesEnd !== NotEnded) return to.ended(writesEnd)
        clientWrites.trySend(Written.Finished).isSuccess
        to.written()
    }

    override fun stop(code: EndCode) = Unit

    override suspend fun abort(code: EndCode) {
        clientWrites.trySend(Written.Aborted).isSuccess
        close()
    }

    override suspend fun close() {
        arrivals.close()
        clientWrites.close()
    }

    private companion object {
        val NotEnded: End = End.WeClosed(EndCode.None)
        const val MOST_UTF8_PER_CHAR = 3
    }
}
