@file:OptIn(InternalIoApi::class, ExperimentalAtomicApi::class, com.ditchoom.buffer.InternalBufferApi::class)
@file:MustUseReturnValues

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.pool.forEachRunInPlace
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.PartAlreadyRead
import com.ditchoom.outcome.ReadAllFailed
import com.ditchoom.outcome.orReturn
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Every byte [retainAll] kept, as the pieces the link delivered, in order: each held with [Lent.retain], so a
 * link that can let its buffers go (a socket, a file, an in-memory stream) lends the very buffers the bytes arrived in and nothing
 * is copied. What is copied, once, is a body's many pieces of less than 1 KiB, and what is more than its connection lets go of ([Lent.retain]). The caller owns them: [close] gives every piece back (once; a second close does nothing, and any thread may make it).
 * A use after [close] throws [KeptBytesClosed].
 *
 * Read them in place with [forEachRun], or join them with [contiguous] when a library needs one buffer: that is one copy, and
 * the only one.
 */
class KeptBytes
    @InternalIoApi
    constructor(
        parts: List<ByteSegments>,
    ) : AutoCloseable {
        private sealed interface Held {
            class Open(
                val parts: List<ByteSegments>,
            ) : Held

            data object Released : Held
        }

        private val held = AtomicReference<Held>(Held.Open(parts))

        private fun open(): List<ByteSegments> =
            when (val now = held.load()) {
                is Held.Open -> now.parts
                Held.Released -> throw KeptBytesClosed()
            }

        /** How many bytes there are, all the pieces together. */
        val size: ByteCount
            get() {
                var total = 0L
                for (part in open()) total += part.size.inWholeBytes
                return total.bytes
            }

        /** Runs [block] on each piece's bytes in the order they arrived, in place: no byte copied, each view valid only inside its call. */
        fun forEachRun(block: (ReadBuffer) -> Unit) {
            for (part in open()) part.forEachRun(block)
        }

        /**
         * All the bytes in one buffer of the caller's own, ready to read, from [factory] (pass the transport's injected one),
         * which the caller frees. It copies every byte once, even when there is a single piece: a piece's memory belongs to the
         * link it came from and is not handed out, so reach for [forEachRun] when the bytes can be read where they are.
         */
        fun contiguous(factory: BufferFactory = BufferFactory.Default): PlatformBuffer {
            val own = factory.allocate(size.toIntOrThrow().bytes)
            for (part in open()) part.forEachRunInPlace { own.write(it) }
            own.resetForRead()
            return own
        }

        /** Gives every piece back. The first close does; every later one does nothing. */
        override fun close() {
            val was = held.exchange(Held.Released)
            if (was is Held.Open) for (part in was.parts) part.close()
        }

        override fun toString(): String =
            when (val now = held.load()) {
                is Held.Open -> "KeptBytes(${now.parts.size} pieces)"
                Held.Released -> "KeptBytes(closed)"
            }
    }

/** [KeptBytes] were used after they were closed: [KeptBytes.contiguous] what must outlive them first. */
class KeptBytesClosed
    @InternalIoApi
    constructor() : IllegalStateException() {
        override val message: String get() = "kept bytes were used after they were closed: contiguous() what must outlive them"
    }

/**
 * Reads this link to its end and keeps every piece it delivers, as [KeptBytes] the caller owns and closes (`use`). Each piece is
 * held with [Lent.retain]: a link that can hand its own memory over (a socket, a file, an in-memory stream) lends the buffers the
 * bytes arrived in, so nothing is copied; one that cannot copies each piece once as it arrives, into a buffer from the link's
 * injected factory (the one the transport was given), which closing the [KeptBytes] gives back. [KeptBytes.contiguous] joins them
 * in one buffer when one is needed, one copy more.
 *
 * A flow-controlled link whose pieces are the transport's own receive memory (HTTP/3's QUIC stream) copies once per piece: the
 * peer's send credit is paid back when that memory is released (RFC 9000 section 4.1), so holding the pieces would hold the
 * credit, and a body larger than the window would stall for good. The copy is what lets the credit flow back as each piece is read.
 * An HTTP/2 stream (RFC 9113 section 5.2) does not wait for that: keeping a piece pays its credit at once (`CreditedRun`), so the peer's
 * window reopens while the body is held.
 *
 * A connection that holds unread bytes in read buffers of its own up to a bound (`heldBytes`: HTTP/1.1, HTTP/2, a tunnel) lends those, and
 * lets go of as many as half of that bound at once: a body up to that size is kept in them, and what comes after is copied. HTTP/2 may have copied a
 * piece once before, to have it lie with others of its stream ([com.ditchoom.io.chunk.KeptMemory]). What is held is the
 * caller's and bounded by [limit] alone: it takes nothing from what the connection may hold, which therefore reads on.
 *
 * ```kotlin given="body: ByteIn, parse: (ReadBuffer) -> Unit"
 * body.retainAll(1.MiB).orReturn { return Outcome.failed(it) }.use { kept -> parse(kept.contiguous()) }
 * ```
 *
 * Each piece held is an object beside its bytes, so a body may bring one for each KiB of it and 32 more. Past that, what comes in less than 1 KiB
 * is copied, once, behind the last into a buffer of the link's factory: a peer that sends an octet at a time costs a body of [limit], not of its pieces.
 *
 * [limit] bounds what is held, and growth stops there: the piece that would take the total past it (or past [Int.MAX_VALUE], which
 * the kept bytes' size cannot pass) fails the read with [End.Overrun] on [Limit.MessageBytes] before it is held, and what was held
 * is released. The rest of the body stays unread, for the caller to close, cancel or read on piece by piece; asked for everything again, the
 * link answers [PartAlreadyRead], because what was held is gone and the rest is not the whole. So does one whose [retainAll] failed otherwise, or
 * was cancelled, with something held. What other reads took before the first [retainAll] is theirs: it reads on from there.
 *
 * Each wait for a piece is without an end of its own here: a link that bounds its reads itself (the content of a request on a server) ends the
 * whole read when that passes, with [End.Lost]. Holding the pieces never stalls the link: the peer is credited as each piece is read (HTTP/3)
 * or kept (HTTP/2), not when it is released.
 *
 * The failure is the [End] the link ended with when it did not end as [End.PeerFinished]; a body the peer got wrong throws as
 * its reads do, with what was held released first.
 */
suspend fun ByteIn.retainAll(limit: ByteCount): Outcome<KeptBytes, ReadAllFailed> {
    val reads = scopedReads
    if (!reads.hasAll()) return Outcome.failed(PartAlreadyRead)
    val bound = minOf(limit.inWholeBytes, Int.MAX_VALUE.toLong())
    val kept = Keeping(reads)
    try {
        val end =
            readEach {
                if (remaining > 0) {
                    if (kept.held + remaining > bound) {
                        kept.letGo()
                        return Outcome.failed(End.Overrun(Limit.MessageBytes, bound))
                    }
                    kept.keep(this)
                }
            }
        if (end != End.PeerFinished) {
            // Any other end is the link's for good, and every later read answers it.
            if (end is End.Lost) kept.letGo() else kept.release()
            return Outcome.failed(end)
        }
        return Outcome.ok(KeptBytes(kept.all()))
    } catch (thrown: Throwable) {
        kept.letGo()
        throw thrown
    }
}

/** What a [retainAll] of [reads] holds so far. */
private class Keeping(
    private val reads: ScopedReads,
) {
    /** The buffer that small pieces are joined in, one behind the other. */
    private sealed interface Joining {
        data object Nothing : Joining

        class Into(
            val buffer: PlatformBuffer,
        ) : Joining
    }

    private val parts = ArrayList<ByteSegments>()
    private var joining: Joining = Joining.Nothing

    /** How many bytes. */
    var held = 0L
        private set

    fun keep(lent: Lent) {
        held += lent.remaining
        val open = joining
        if (open is Joining.Into) {
            // Whatever its size: the buffer is filled before anything comes after it, so no part of one is wasted.
            lent.readInto(open.buffer).let { }
            if (open.buffer.hasRemaining()) return
            joined(open.buffer)
        }
        val left = lent.remaining
        if (left == 0) return
        if (parts.size < FEW) {
            parts += lent.retain()
            return
        }
        if ((left >= PIECE || parts.size < FEW + held / PIECE) && lent.handOverTo(parts)) return
        // As large as what is held already, so what is not filled at the end is never more than that.
        val buffer = reads.keepsIn.allocate(maxOf(left.toLong(), held.coerceIn(PIECE.toLong(), MOST_JOINED)).bytes)
        joining = Joining.Into(buffer)
        lent.readInto(buffer).let { }
    }

    private fun joined(buffer: PlatformBuffer) {
        joining = Joining.Nothing
        buffer.resetForRead()
        parts += byteSegmentsOfChunk(buffer)
    }

    /** All of it, which is the caller's now. */
    fun all(): List<ByteSegments> {
        val open = joining
        if (open is Joining.Into) joined(open.buffer)
        return parts
    }

    fun release() {
        for (part in all()) part.close()
        parts.clear()
    }

    /** As [release], and no later read of everything has it all. */
    fun letGo() {
        if (held > 0) reads.partDropped()
        release()
    }

    private companion object {
        /** A smaller piece costs more as an object than as bytes. */
        const val PIECE = 1024

        /** So many pieces are kept as they came however small they are: the bodies of ordinary messages. */
        const val FEW = 32
        const val MOST_JOINED = 65_536L
    }
}

/**
 * [retainAll], then [block] on the [KeptBytes] for as long as it runs, and they are closed when it returns or throws: the bytes are
 * read in place and kept by nobody. To keep them past [block], call [retainAll] and close them yourself; to hold one buffer,
 * [KeptBytes.contiguous].
 *
 * ```kotlin given="body: ByteIn"
 * val sum = body.readAll(1.MiB) { all -> var n = 0L; all.forEachRun { n += it.remaining() }; n }.orReturn { return Outcome.failed(it) }
 * ```
 *
 * The limit and the failures are [retainAll]'s. To look at the beginning first and go on, read it with the verbs that take a part ([readEach], or a
 * read on the stream) and then the rest the same way: [readAll] after them answers [PartAlreadyRead], never the rest as the whole.
 */
suspend fun <R> ByteIn.readAll(
    limit: ByteCount,
    block: suspend (KeptBytes) -> R,
): Outcome<R, ReadAllFailed> {
    val kept = retainAll(limit).orReturn { why -> return Outcome.failed(why) }
    return kept.use { Outcome.ok(block(it)) }
}
