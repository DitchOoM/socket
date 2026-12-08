package com.ditchoom.socket

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.outcome.Failure
import com.ditchoom.socket.io.NotNow
import com.ditchoom.socket.io.NowWrite
import com.ditchoom.socket.io.Staging
import com.ditchoom.socket.io.WriteRoute

/**
 * A link's scoped sends: what the [ByteOut] verbs are inlined over. As [ScopedReads], a send the link takes at once makes
 * no call that suspends, and so allocates nothing.
 */
@InternalSocketApi
class ScopedSends internal constructor(
    private val route: WriteRoute,
    private val reads: ScopedReads,
) {
    /** Sends [bytes] now: [Unit], the [Failure] why not, or what [sendWaiting] goes on with. A bounded send always waits there. */
    @PublishedApi
    internal fun sendNow(
        bytes: ReadBuffer,
        policy: WritePolicy,
    ): Any =
        when {
            !bytes.hasRemaining() -> Unit
            policy == WritePolicy.UntilClosed -> settled(route.now(bytes))
            else -> NotNow
        }

    /** After [sendNow] answered neither: the rest of it, waiting as [policy] allows. */
    @PublishedApi
    internal suspend fun sendWaiting(
        now: Any,
        bytes: ReadBuffer,
        policy: WritePolicy,
    ): Any =
        try {
            if (now is NowWrite) now.await() else route.write(bytes, policy.toDeadline())
            Unit
        } catch (e: SocketException) {
            reads.sendFailure(e)
        }

    /** [value] encoded into a buffer [sendDone] takes back. */
    @PublishedApi
    internal fun <T> encoded(
        value: T,
        encoder: Encoder<T>,
    ): PlatformBuffer = Staging.encoded(value, encoder)

    /** The send of [bytes] answered [Unit]: nothing reads them any more. After any other answer the link may still, so they are left to the collector. */
    @PublishedApi
    internal fun sendDone(bytes: PlatformBuffer) = Staging.giveBack(bytes)

    private fun settled(answer: Any): Any =
        when (answer) {
            is SocketException -> reads.sendFailure(answer)
            is Throwable -> throw answer
            else -> answer
        }
}
