@file:MustUseReturnValues

package com.ditchoom.io

import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome

/**
 * Opens and accepts bidirectional streams of type [S]: QUIC, WebTransport, HTTP/2 and data channels implement it (HTTP/2's streams reset on the stream, not through ResettableSendStream). It says
 * nothing about resetting or stopping: that is [S]'s own, through [ResettableSendStream] and [StoppableReceiveStream].
 */
@ExperimentalIoApi
@SubclassOptInRequired(InternalIoApi::class)
interface BidiStreams<out S> {
    /**
     * Opens a stream, waiting at the peer's stream limit as [wait] allows, and answers it or why none was opened ([StreamNotOpened]). A bound
     * that passes opens nothing: unlike a write's deadline it ends no stream and no connection.
     */
    suspend fun open(wait: Deadline = Deadline.UntilClosed): Outcome<S, StreamNotOpened>

    /**
     * Hands every stream the peer opens to [each], in the order the peer opened them, each in its own child coroutine of
     * the caller. Answers the [End] the connection came to once every [each] has returned.
     *
     * A stream is handed over once the peer is confirmed: its bytes are never a replay. One that came in 0-RTT data waits for the handshake, and
     * no other stream waits with it; when the connection ends first, no block runs for it. Only the connection of a server that was bound to
     * accept 0-RTT has a call that hands such a stream over at once, as an [Arrival] (QUIC's `acceptEachEarly`).
     *
     * A stream lives as long as its [each] block: it is the owner's scope-only rule. Read and write it inside the block; a stream
     * kept past it is a stream already ended. When the block is over, the engine ends what it left open:
     *
     * - It returned: the sending direction is finished, behind everything the block wrote. The peer reads that as the whole answer.
     * - It was cancelled, itself or with the caller, or it never got to run: the sending direction is reset, so the peer never takes half an
     *   answer for a whole one.
     * - It threw: the sending direction is reset at once.
     * - Cancelled or thrown out of, a block keeps the finish it asked for: a direction whose [closeWrite][SendStream.closeWrite] it had called is
     *   finished, also when that call was still waiting, because the answer was complete. The one exception is a stream used as a byte link: a
     *   finish that still waits there behind a write is reset, because the bytes of that write are still in the caller's memory.
     * - In every case a receiving direction that was not read to its end is stopped.
     *
     * A cancelled caller takes no stream with it: one that no block was given yet waits for the next call.
     *
     * A stream the peer opened is not seen until a byte of it arrives (a peer cannot announce a stream it never wrote on).
     */
    suspend fun acceptEach(each: suspend (S) -> Unit): End
}

/**
 * Opens send-only streams and accepts receive-only ones: QUIC and WebTransport implement it; HTTP/2 and SCTP do not, and
 * implement only [BidiStreams]. The bounds are the direction: what is opened can only be written, what is accepted can only be read.
 */
@ExperimentalIoApi
@SubclassOptInRequired(InternalIoApi::class)
interface UniStreams<out Out : SendStream, out In : ReceiveStream> {
    /** Opens a send-only stream, waiting at the peer's unidirectional limit as [wait] allows (see [BidiStreams.open]). */
    suspend fun openUni(wait: Deadline = Deadline.UntilClosed): Outcome<Out, StreamNotOpened>

    /** As [BidiStreams.acceptEach], for the receive-only streams the peer opens. */
    suspend fun acceptUniEach(each: suspend (In) -> Unit): End
}
