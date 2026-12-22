package com.ditchoom.http.client

import com.ditchoom.buffer.ReadBuffer
import kotlinx.coroutines.flow.FlowCollector

/** Where the content of a call's 2xx goes. Any other answer's is always kept whole, within the client's bound. */
internal sealed interface Delivery {
    /** Kept until it is whole, then decoded; also what has begun of a response whose content goes nowhere yet. */
    object Decoded : Delivery

    /** To [each] on the caller, piece by piece. One per exchange, used again: only the caller reads it. */
    class ToCaller : Delivery {
        var each: FlowCollector<ReadBuffer> = NoHandler
    }

    /** To [each] on the connection's thread, as each piece is read. One per exchange, used again once the lane is done with it. */
    class OnConnection : Delivery {
        var each: PieceHandler = NoPieceHandler
    }

    /** Lent to the caller's block, through [content]. */
    class ToBlock(
        val content: LentContent,
    ) : Delivery
}

/** No handler between calls. */
internal object NoHandler : FlowCollector<ReadBuffer> {
    override suspend fun emit(value: ReadBuffer) = Unit
}
