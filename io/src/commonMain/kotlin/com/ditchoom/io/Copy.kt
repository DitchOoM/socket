@file:OptIn(InternalIoApi::class)
@file:MustUseReturnValues

package com.ditchoom.io

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome

/**
 * Moves bytes from [from] to [to] until [from] ends, and answers how many moved. Each read of
 * [from] is lent in place and sent as it is: no copy in user space beyond the one the read itself made, and no buffer of
 * this function's own.  *
 * The answer is a count when [from] finished in order ([End.PeerFinished], a file's end). It is a
 * failure when [from] ended any other way (the [End] it came to, which a caller reads as it reads `readEach`'s), when a read
 * waited past [from]'s `readPolicy` (`DeadlinePassed`, after which both ends are still usable), or when [to] failed a send
 * (as `send` answers it, [policy] bounding each). A failure does not say how far it got: bound a transfer you may want to
 * resume with an [Extent] of [Extent.Bytes] (it stops after that many bytes; the bytes of the last read beyond it stay [from]'s, for its next read) and count what the destination holds.
 *
 * This is the chunk path. A pair that can move a span in the kernel (`sendfile`, `splice`) will take it behind this same
 * call once an A/B sets where it pays; no caller changes.
 *
 * @throws ReadInProgress when another read of [from] is running.
 */
@ExperimentalIoApi
suspend fun copy(
    from: ByteIn,
    to: ByteOut,
    extent: Extent = Extent.ToEnd,
    policy: Deadline = to.writePolicy,
): Outcome<ByteCount, Failure> {
    val limit = if (extent is Extent.Bytes) extent.count.inWholeBytes else Long.MAX_VALUE
    var moved = 0L
    while (moved < limit) {
        from
            .read {
                val bytes = unguarded()
                val take = minOf(bytes.remaining().toLong(), limit - moved).toInt()
                val before = bytes.position()
                val ceiling = bytes.limit()
                bytes.setLimit(before + take)
                try {
                    to.write(bytes, policy).fold({}, { return Outcome.failed(it) })
                } finally {
                    moved += bytes.position() - before
                    bytes.setLimit(ceiling)
                }
            }.fold({}, { why -> return if (why === End.PeerFinished) Outcome.ok(moved.bytes) else Outcome.failed(why) })
    }
    return Outcome.ok(moved.bytes)
}
