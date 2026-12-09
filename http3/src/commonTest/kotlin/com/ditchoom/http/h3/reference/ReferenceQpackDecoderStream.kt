package com.ditchoom.http.h3.reference

import com.ditchoom.http.h3.Http3StreamId
import com.ditchoom.http.h3.InsertCount
import com.ditchoom.http.h3.QpackDecoderInstruction
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// Frozen: what com.ditchoom.socket.http3 had at 417f5cb97, for QpackReferenceTests to hold QPACK to.

internal abstract class ReferenceQpackDecoderStream {
    private val lock = Mutex()

    private var acknowledgedInsertCount = InsertCount.ZERO

    protected abstract suspend fun write(instruction: QpackDecoderInstruction): ReferenceDecoderStreamWrite

    suspend fun acknowledgeSection(
        streamId: Http3StreamId,
        requiredInsertCount: InsertCount,
    ) = withOwnedLock {
        if (write(QpackDecoderInstruction.SectionAck(streamId)) is ReferenceDecoderStreamWrite.NotSent) return@withOwnedLock
        if (requiredInsertCount > acknowledgedInsertCount) acknowledgedInsertCount = requiredInsertCount
    }

    suspend fun reportInsertsUpTo(upTo: InsertCount) =
        withOwnedLock {
            val increment = upTo.advanceFrom(acknowledgedInsertCount) ?: return@withOwnedLock
            if (write(QpackDecoderInstruction.InsertCountIncrement(increment)) is ReferenceDecoderStreamWrite.NotSent) {
                return@withOwnedLock
            }
            acknowledgedInsertCount = upTo
        }

    suspend fun cancelStream(streamId: Http3StreamId) =
        withOwnedLock {
            write(QpackDecoderInstruction.StreamCancellation(streamId))
            Unit
        }

    private suspend inline fun <T> withOwnedLock(crossinline body: suspend () -> T): T =
        lock.withLock(currentCoroutineContext()[Job]) { body() }
}

internal sealed interface ReferenceDecoderStreamWrite {
    data object Sent : ReferenceDecoderStreamWrite

    data class NotSent(
        val why: NotSentReason,
    ) : ReferenceDecoderStreamWrite

    sealed interface NotSentReason {
        data class ConnectionClosed(
            val cause: Throwable,
        ) : NotSentReason

        data object StreamNotOpen : NotSentReason
    }
}
