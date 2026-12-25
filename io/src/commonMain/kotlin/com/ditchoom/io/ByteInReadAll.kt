@file:OptIn(InternalIoApi::class, ExperimentalAtomicApi::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.forEachRunInPlace
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Every byte [retainAll] kept, as the pieces the link delivered, in order and never joined: each held with [Lent.retain], so a
 * link that can let its buffers go (a socket, a file, an in-memory stream) lends the very buffers the bytes arrived in and nothing
 * is copied. The caller owns them: [close] gives every piece back (once; a second close does nothing, and any thread may make it).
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
 * An HTTP/2 stream (RFC 9113 section 5.2) does not copy: keeping a piece pays its credit at once (`CreditedRun`) and pins its memory
 * until you close the [KeptBytes], so the peer's window reopens while the body is held, and the held memory is bounded by [limit]
 * and by the connection's held-bytes limit (`Limits.maxHeldBytes`).
 *
 * ```
 * response.body.retainAll(1.MiB).orReturn { why -> return why }.use { kept -> library.parse(kept.contiguous()) }
 * ```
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
suspend fun ByteIn.retainAll(limit: ByteCount): Outcome<KeptBytes> {
    val reads = scopedReads
    if (!reads.hasAll()) return Outcome.failed(PartAlreadyRead)
    val parts = ArrayList<ByteSegments>()
    val bound = minOf(limit.inWholeBytes, Int.MAX_VALUE.toLong())
    var held = 0L
    try {
        val end =
            readEach {
                val n = remaining
                if (n > 0) {
                    if (held + n > bound) {
                        if (parts.isNotEmpty()) reads.partDropped()
                        releaseAll(parts)
                        return Outcome.failed(End.Overrun(Limit.MessageBytes, bound))
                    }
                    held += n
                    parts += retain()
                }
            }
        if (end != End.PeerFinished) {
            // Any other end is the link's for good, and every later read answers it.
            if (end is End.Lost && parts.isNotEmpty()) reads.partDropped()
            releaseAll(parts)
            return Outcome.failed(end)
        }
        return Outcome.ok(KeptBytes(parts))
    } catch (thrown: Throwable) {
        if (parts.isNotEmpty()) reads.partDropped()
        releaseAll(parts)
        throw thrown
    }
}

private fun releaseAll(parts: ArrayList<ByteSegments>) {
    for (part in parts) part.close()
    parts.clear()
}

/**
 * [retainAll], then [block] on the [KeptBytes] for as long as it runs, and they are closed when it returns or throws: the bytes are
 * read in place and kept by nobody. To keep them past [block], call [retainAll] and close them yourself; to hold one buffer,
 * [KeptBytes.contiguous].
 *
 * ```
 * val sum = response.body.readAll(1.MiB) { all -> var n = 0L; all.forEachRun { n += it.remaining() }; n }.orReturn { why -> return why }
 * ```
 *
 * The limit and the failures are [retainAll]'s. To look at the beginning first and go on, read it with the verbs that take a part ([readEach], or a
 * read on the stream) and then the rest the same way: [readAll] after them answers [PartAlreadyRead], never the rest as the whole.
 */
suspend fun <R> ByteIn.readAll(
    limit: ByteCount,
    block: suspend (KeptBytes) -> R,
): Outcome<R> {
    val kept = retainAll(limit).orReturn { why -> return Outcome.failed(why) }
    return kept.use { Outcome.ok(block(it)) }
}
