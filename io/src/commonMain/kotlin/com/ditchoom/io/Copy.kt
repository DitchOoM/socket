@file:OptIn(InternalIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome

/**
 * Moves bytes from [from] to [to] until [from] ends, and answers how many moved. Each read of
 * [from] is lent in place and sent as it is: no copy in user space beyond the one the read itself made, and no buffer of
 * this function's own.  *
 * The answer is a count when [from] finished in order ([End.PeerFinished], a file's end). It is a
 * failure when [from] ended any other way (the [End] it came to, which a caller reads as it reads `readEach`'s), when a read
 * waited past [from]'s `readPolicy` (`DeadlinePassed`, after which both ends are still usable), or when [to] failed a send
 * (as `send` answers it, [policy] bounding each). A failure does not say how far it got: bound a transfer you may want to
 * resume with the overload that takes a limit and count what the destination holds.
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
    policy: Deadline = to.writePolicy,
): Outcome<ByteCount> = copy(from, to, Room.Unbounded, policy)

/** [copy] that stops after [limit] bytes have moved; the bytes of the last read beyond [limit] stay [from]'s, for its next read. */
@ExperimentalIoApi
suspend fun copy(
    from: ByteIn,
    to: ByteOut,
    limit: ByteCount,
    policy: Deadline = to.writePolicy,
): Outcome<ByteCount> = copy(from, to, Room.AtMost(limit), policy)

/** How many bytes a copy may move: as many as [from] has, or at most a count. */
private sealed interface Room {
    /** Whether a copy that has moved [moved] bytes may read on. */
    fun open(moved: Long): Boolean

    /** Of a read's [available] bytes, how many a copy that has moved [moved] may take. */
    fun allow(
        available: Long,
        moved: Long,
    ): Int

    data object Unbounded : Room {
        override fun open(moved: Long) = true

        override fun allow(
            available: Long,
            moved: Long,
        ) = available.toInt()
    }

    data class AtMost(
        val bytes: ByteCount,
    ) : Room {
        override fun open(moved: Long) = moved < bytes.inWholeBytes

        override fun allow(
            available: Long,
            moved: Long,
        ) = minOf(available, bytes.inWholeBytes - moved).toInt()
    }
}

private suspend fun copy(
    from: ByteIn,
    to: ByteOut,
    room: Room,
    policy: Deadline,
): Outcome<ByteCount> {
    var moved = 0L
    while (room.open(moved)) {
        from
            .read { lent ->
                val bytes = lent.unguarded()
                val take = room.allow(bytes.remaining().toLong(), moved)
                val before = bytes.position()
                val ceiling = bytes.limit()
                bytes.setLimit(before + take)
                try {
                    to.send(bytes, policy).fold({}, { return Outcome.failed(it) })
                } finally {
                    moved += bytes.position() - before
                    bytes.setLimit(ceiling)
                }
            }.fold({}, { why -> return if (why === End.PeerFinished) Outcome.ok(moved.bytes) else Outcome.failed(why) })
    }
    return Outcome.ok(moved.bytes)
}
