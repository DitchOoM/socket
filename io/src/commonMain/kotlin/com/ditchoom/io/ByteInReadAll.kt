@file:OptIn(InternalIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.Outcome

/**
 * Every byte [readAll] collected, as the one view its block reads: the chunks the link delivered, each held with
 * [Lent.retain], never joined. Valid only while the block runs: the chunks are released when it returns, and a use after
 * that fails as a closed [ByteSegments] does. [copy] what must outlive the block.
 */
class Gathered
    @InternalIoApi
    constructor(
        private val parts: List<ByteSegments>,
    ) {
        /** How many bytes there are, all the chunks together. */
        val size: ByteCount
            get() {
                var total = 0L
                for (part in parts) total += part.size.inWholeBytes
                return total.bytes
            }

        /** Runs [block] on each chunk's bytes in the order they arrived, no byte copied. */
        fun forEachRun(block: (ReadBuffer) -> Unit) {
            for (part in parts) part.forEachRun(block)
        }

        /** All the bytes in one buffer of the caller's own, ready to read, which the caller frees: the only way to keep them. */
        fun copy(factory: BufferFactory = BufferFactory.Default): PlatformBuffer {
            val own = factory.allocate(size.toIntOrThrow().bytes)
            forEachRun { own.write(it) }
            own.resetForRead()
            return own
        }
    }

/**
 * Reads this link to its end, holding every chunk it delivers with [Lent.retain], then runs [block] on all of them as one
 * [Gathered] view. The chunks are released when [block] returns or throws; [Gathered.copy] is the only way to keep the bytes.
 *
 * ```
 * val text = response.body.readAll(1.MiB) { all -> all.copy().readText() }.orReturn { why -> return why }
 * ```
 *
 * A link that can hand its own memory over holds it unmoved; one that cannot (an HTTP/3 body's bytes are its stream's own,
 * reused for the next piece) copies each chunk once as it arrives. Either way the chunks held are the only memory this takes, and
 * [limit] is its bound: the chunk that would take the total past [limit] fails the read with [End.Overrun] on [Limit.MessageBytes]
 * before it is held, [block] does not run, and what was held is released. The rest of the body stays unread, for the caller to
 * close or cancel. Holding the chunks never stalls the link: the peer is credited as each chunk is read, not when it is released.
 *
 * The failure is the [End] the link ended with when it did not end as [End.PeerFinished]; a body the peer got wrong throws as
 * its reads do.
 */
suspend fun <R> ByteIn.readAll(
    limit: ByteCount,
    block: suspend (Gathered) -> R,
): Outcome<R> {
    val parts = ArrayList<ByteSegments>()
    val bound = limit.inWholeBytes
    var held = 0L
    try {
        val end =
            readEach {
                val n = remaining
                if (n > 0) {
                    if (held + n > bound) return Outcome.failed(End.Overrun(Limit.MessageBytes, bound))
                    held += n
                    parts += retain()
                }
            }
        if (end != End.PeerFinished) return Outcome.failed(end)
        return Outcome.ok(block(Gathered(parts)))
    } finally {
        for (part in parts) part.close()
    }
}
