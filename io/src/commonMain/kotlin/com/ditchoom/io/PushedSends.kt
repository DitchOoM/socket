package com.ditchoom.io

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.Staging
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration

/**
 * The [ScopedSends] of a byte sink that takes one whole buffer at a time and answers an [Outcome], never an exception: a
 * file. Each send's bytes go out whole and one caller's sends in the order it made them, as on a socket; two callers wait
 * for each other, never interleave. [write] takes every remaining byte of its buffer or answers why not.
 *
 * A send never completes at once (a file takes its bytes on a call that suspends), so [sendNow] answers [NotNow] and
 * [sendWaiting] does the work.
 */
@InternalIoApi
class PushedSends(
    private val write: suspend (ReadBuffer, Duration) -> Outcome<Unit>,
) : ScopedSends() {
    private val order = Mutex()

    override fun sendNow(
        bytes: ReadBuffer,
        policy: Deadline,
    ): Any = if (bytes.hasRemaining()) NotNow else Unit

    override suspend fun sendWaiting(
        now: Any,
        bytes: ReadBuffer,
        policy: Deadline,
    ): Any =
        order.withLock {
            write(bytes, policy.toDuration()).fold({ Unit }, { failure: Failure -> failure })
        }

    override fun <T> valueNow(
        value: T,
        encoder: Encoder<T>,
    ): Any = Staging.encoded(value, encoder)

    /** Never: [valueNow] answers the buffer. */
    override suspend fun <T> valueWaiting(
        value: T,
        encoder: Encoder<T>,
        policy: Deadline,
    ): Any = NotNow

    override fun sendDone(bytes: PlatformBuffer) = Staging.giveBack(bytes)
}
