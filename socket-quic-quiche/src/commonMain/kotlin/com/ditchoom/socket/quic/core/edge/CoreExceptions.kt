package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.quic.QuicStreamSide
import com.ditchoom.socket.quic.core.udp.SpecLayoutMismatch

/** A connect was given a set of loops that has been closed. */
internal class CoreLoopsClosed : IllegalStateException()

/** The platform refused the thread a loop needs, with [thrown]: nothing was opened, and the call may be made again. */
internal fun loopThreadRefused(thrown: Throwable): Nothing = throw CoreLoopThreadRefused(thrown)

internal class CoreLoopThreadRefused(
    thrown: Throwable,
) : IllegalStateException(thrown)

/** The native library this process loaded does not lay out the socket spec block as this code does. */
internal class CoreSpecLayoutMismatch(
    val mismatch: SpecLayoutMismatch,
) : IllegalStateException()

/** A call on the [side] of a unidirectional stream that it does not have; distinct from a side the caller closed. */
internal class QuicStreamDirectionAbsent(
    val streamId: Long,
    val side: QuicStreamSide,
) : UnsupportedOperationException()

/** A write quiche refused for a reason of its own, by quiche's code. */
internal class QuicStreamWriteFailed(
    val streamId: Long,
    val quicheCode: Int,
) : Exception()

/** What a typed stream throws: [failure] says which rule the frame or the call broke. */
internal class QuicTypedStreamException(
    val streamId: Long,
    val failure: TypedFailure,
) : Exception()
