package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.NowWrite
import com.ditchoom.io.chunk.Staging
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.outcome.Failure

/**
 * The [ScopedSends] of a link that writes one buffer after another through [route]: a socket, a file, an in-memory sink.
 * What the route throws means a [Failure] for the link by [failures]; a transport counts what it hands over by overriding
 * [counted].
 *
 * Every override here is final: an open override of a suspend member spills `this` into its continuation, which measured
 * +16 B a round trip on the JVM against the same code in a final class.
 */
@InternalIoApi
open class ChunkedSends(
    private val route: WriteRoute,
    private val failures: ThrownFailures,
    memory: BufferFactory = BufferPool.io,
) : ScopedSends() {
    private val staging = Staging(memory)

    final override fun sendNow(
        bytes: ReadBuffer,
        policy: Deadline,
    ): Any =
        when {
            !bytes.hasRemaining() -> Unit
            policy == Deadline.UntilClosed -> {
                counted(bytes)
                settled(route.now(bytes))
            }
            else -> NotNow
        }

    final override suspend fun sendWaiting(
        now: Any,
        bytes: ReadBuffer,
        policy: Deadline,
    ): Any =
        try {
            if (now is NowWrite) {
                now.await()
            } else {
                counted(bytes)
                route.write(bytes, policy.toDuration())
            }
            Unit
        } catch (e: Exception) {
            failures.failure(e)
        }

    final override fun <T> valueNow(
        value: T,
        encoder: Encoder<T>,
    ): Any = staging.encoded(value, encoder)

    /** Never: [valueNow] answers the buffer. */
    final override suspend fun <T> valueWaiting(
        value: T,
        encoder: Encoder<T>,
        policy: Deadline,
    ): Any = NotNow

    final override fun sendDone(bytes: PlatformBuffer) = staging.giveBack(bytes)

    /** [bytes] are handed to the link: a transport counts them for its observer. */
    protected open fun counted(bytes: ReadBuffer) {}

    private fun settled(answer: Any): Any =
        when (answer) {
            is Throwable -> failures.failure(answer)
            else -> answer
        }
}
