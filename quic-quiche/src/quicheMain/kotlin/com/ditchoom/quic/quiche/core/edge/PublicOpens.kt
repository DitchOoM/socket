package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.Deadline
import com.ditchoom.io.StreamNotOpened
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.asEnd
import com.ditchoom.quic.quiche.core.conn.Arrival
import com.ditchoom.quic.quiche.core.stream.StreamKind

/**
 * Opens a bidirectional stream of [core] in its public shape, or answers why none was opened. Inline, as [openSending]
 * is: an open is one suspend frame, its caller's, and no box for its answer.
 */
internal suspend inline fun PublicStreams.openBoth(
    core: CoreConnection,
    wait: Deadline,
): Outcome<CoreBidiStream, StreamNotOpened> =
    core.opening(StreamKind.Bidirectional, wait.toDuration(), kotlinx.coroutines.currentCoroutineContext()).settled(
        { id -> Outcome.ok(both(core.halves.openedSend(id), core.halves.openedReceive(id), Arrival.Confirmed)) },
        { Outcome.failed(notOpened(it)) },
    )

/** Opens a stream of [core] this side only sends on, in its public shape, or answers why none was opened. */
internal suspend inline fun PublicStreams.openSending(
    core: CoreConnection,
    wait: Deadline,
): Outcome<CoreSendStream, StreamNotOpened> =
    core.opening(StreamKind.Unidirectional, wait.toDuration(), kotlinx.coroutines.currentCoroutineContext()).settled(
        { id -> Outcome.ok(sending(core.halves.openedSendOnly(id))) },
        { Outcome.failed(notOpened(it)) },
    )

/** What a refused open is to its caller: the connection's end or a passed bound as a value, or a failure of the open's own, which raises. */
internal fun notOpened(answer: OpenAnswer.Failed): StreamNotOpened =
    when (val failure = answer.failure) {
        is OpFailure.DeadlinePassed -> StreamNotOpened.DeadlinePassed
        is Raised.ConnEnded -> StreamNotOpened.ConnectionEnded(publicEndOf(failure.end).asEnd())
        is Raised.PastClose -> StreamNotOpened.ConnectionEnded(publicEndOf(failure.end).asEnd())
        is Raised.ReadRefused, is Raised.Thrown, is Raised.StreamClosed, is Raised.ReadInProgress,
        is Raised.NoSuchDirection, is Raised.NotNative, is Raised.FactoryNotNative, is Raised.RouteUnresolved,
        is Raised.OutsideConnection, is Raised.LinkAfterUse,
        is Raised.LoopsClosed, is Raised.StreamsHandled, is Raised.SocketRefused,
        is Raised.NoAllowedNetwork, is Raised.AccessDenied, is Raised.ChainRefused,
        -> raise(failure, answer.during)
    }
