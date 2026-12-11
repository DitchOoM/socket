@file:OptIn(InternalSocketApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package com.ditchoom.transport

import com.ditchoom.io.ScopedSends
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.io.Deadline
import com.ditchoom.io.chunk.NotNow
import com.ditchoom.io.chunk.NowWrite
import com.ditchoom.io.chunk.Staging
import com.ditchoom.transport.io.WriteRoute

/** The [ScopedSends] of a link that writes one buffer after another through [route]. */
@InternalSocketApi
class ChunkedSends(
    private val route: WriteRoute,
    private val reads: ChunkedReads,
) : ScopedSends() {
    override fun sendNow(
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

    override suspend fun sendWaiting(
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
        } catch (e: SocketException) {
            reads.sendFailure(e)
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

    /** [bytes] are handed to the link: counted when an observer watches. */
    private fun counted(bytes: ReadBuffer) {
        val counted = reads.tally
        if (counted is LinkTally.On) counted.bytesOut.addAndFetch(bytes.remaining().toLong())
    }

    private fun settled(answer: Any): Any =
        when (answer) {
            is SocketException -> reads.sendFailure(answer)
            is Throwable -> throw answer
            else -> answer
        }
}

/** The scoped sends of a link that writes through [route]. */
@Suppress("ktlint:standard:function-naming")
@InternalSocketApi
fun ScopedSends(
    route: WriteRoute,
    reads: ChunkedReads,
): ChunkedSends = ChunkedSends(route, reads)
