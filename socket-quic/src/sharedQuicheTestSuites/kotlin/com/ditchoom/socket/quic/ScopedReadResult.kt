package com.ditchoom.socket.quic

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.ByteStream
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.freeIfNeeded
import kotlin.time.Duration

/** What a scoped [read] of a [ByteStream] saw, with the buffer already released: the block's value, the FIN, or a reset. */
internal sealed interface ScopedReadResult<out R> {
    /** Bytes arrived; [value] is what the block returned. The buffer is already released. */
    data class Data<out R>(
        val value: R,
    ) : ScopedReadResult<R>

    /** Clean end-of-stream — the peer sent FIN. The block did not run. */
    data object End : ScopedReadResult<Nothing>

    /** The peer aborted this stream (RESET_STREAM). The block did not run. */
    data object Reset : ScopedReadResult<Nothing>
}

/** Reads the next chunk and hands it to [block], releasing the buffer on every exit path. */
internal suspend fun <R> ByteStream.read(
    deadline: Duration,
    block: suspend (ReadBuffer) -> R,
): ScopedReadResult<R> =
    when (val result = read(deadline)) {
        is ReadResult.Data -> {
            val buffer = result.buffer
            try {
                ScopedReadResult.Data(block(buffer))
            } finally {
                // Not a suspending call, so it runs even once this coroutine is cancelled — which is
                // the path a deadline inside `block` takes, and the one an unscoped caller misses.
                buffer.freeIfNeeded()
            }
        }
        // The implementation already released whatever it had on these arms; there is no buffer here
        // by construction, which is why `block` cannot be given one.
        ReadResult.End -> ScopedReadResult.End
        ReadResult.Reset -> ScopedReadResult.Reset
    }

/**
 * [read] with the stream's own [ByteStream.readPolicy] deciding the deadline — the scoped counterpart of
 * the no-argument [ByteStream.read], and identical to it in every way except that the buffer cannot
 * escape and cannot be forgotten.
 */
internal suspend fun <R> ByteStream.read(block: suspend (ReadBuffer) -> R): ScopedReadResult<R> = read(readPolicy.toDeadline(), block)
