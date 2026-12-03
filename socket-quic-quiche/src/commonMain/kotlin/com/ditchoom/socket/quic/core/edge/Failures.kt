@file:OptIn(com.ditchoom.socket.quic.InternalQuicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.ServerCertificateRejectedException
import com.ditchoom.socket.quic.PinnedRadioUnavailableException
import com.ditchoom.socket.quic.QuicCloseCircumstance
import com.ditchoom.socket.quic.QuicCloseException
import com.ditchoom.socket.quic.QuicConnectionEnd
import com.ditchoom.socket.quic.QuicNativeMemoryRequiredException
import com.ditchoom.socket.quic.QuicRefusedException
import com.ditchoom.socket.quic.QuicStreamAbort
import com.ditchoom.socket.quic.QuicStreamClosedException
import com.ditchoom.socket.quic.QuicStreamException
import com.ditchoom.socket.quic.QuicStreamReadError
import com.ditchoom.socket.quic.QuicStreamReadException
import com.ditchoom.socket.quic.QuicStreamSide
import com.ditchoom.socket.quic.QuicStreamsAlreadyHandledException
import com.ditchoom.socket.quic.QuicWriteTarget
import com.ditchoom.socket.quic.UnresolvedRouteSourceException
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.observe.LoopEnd
import com.ditchoom.socket.quic.core.observe.failure
import com.ditchoom.socket.quic.core.stream.QUICHE_ERR_INVALID_STREAM_STATE
import com.ditchoom.socket.quic.core.stream.QUICHE_ERR_STREAM_RESET
import com.ditchoom.socket.quic.core.stream.QUICHE_ERR_STREAM_STOPPED
import com.ditchoom.socket.quic.core.udp.SpecLayoutMismatch
import com.ditchoom.socket.quic.legacyStreamDeadlinePassed
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.job
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.startCoroutine
import kotlin.time.Duration

/** The one place the edge hands a caller a failure: [failure] resumes this continuation as an exception. */
internal fun <T> CancellableContinuation<T>.fail(
    failure: OpFailure,
    during: QuicCloseCircumstance,
) {
    if (!isActive) return
    when (failure) {
        is OpFailure.DeadlinePassed -> timeOut(failure.bound)
        is Raised -> resumeWithException(exceptionOf(failure, during))
    }
}

/** Raises [failure] on the caller's own thread, for a caller that is not a continuation. */
internal fun raiseFailure(
    failure: OpFailure,
    during: QuicCloseCircumstance,
): Nothing =
    when (failure) {
        is OpFailure.DeadlinePassed -> throw deadlineException(failure.bound)
        is Raised -> raise(failure, during)
    }

/** Raises an option refusal on the caller's thread, before anything is opened; a honoured verdict raises nothing. */
internal fun OptionVerdict.orRefuse() {
    when (this) {
        is OptionVerdict.Honoured -> Unit
        is OptionVerdict.Refused -> throw QuicRefusedException(refusal)
    }
}

/** A cancellation a release ran for leaves as it came. */
internal fun rethrown(cancelled: CancellationException): Nothing = throw cancelled

/** A caller's own failure a release ran for leaves as it came. */
internal fun rethrownUnchanged(failure: Throwable): Nothing = throw failure

/** Raises, on the caller's thread, the cancellation of the job in [context], which a caller that was cancelled has. */
@OptIn(InternalCoroutinesApi::class)
internal fun raiseCancelled(context: CoroutineContext): Nothing = throw context.job.getCancellationException()

/** The exception a zero-length timeout throws, which is what a stream deadline raises everywhere else. */
@Suppress("UNUSED_PARAMETER") // the bound is the caller's; the exception type is the contract
private fun deadlineException(bound: Duration): Throwable {
    val caught = ArrayList<Throwable>(1)
    suspend { legacyStreamDeadlinePassed() }.startCoroutine(
        Continuation(EmptyCoroutineContext) {
            it.onFailure { thrown ->
                caught.add(thrown)
            }
        },
    )
    return caught[0]
}

/** Raises [failure] on the caller's own thread, before any work was handed to the connection. */
internal fun raise(
    failure: Raised,
    during: QuicCloseCircumstance,
): Nothing = throw exceptionOf(failure, during)

/** Raises the close of a connection that ended with the public [end], to a caller who was [during] something. */
internal fun raiseEnded(
    end: QuicConnectionEnd,
    during: QuicCloseCircumstance,
): Nothing = throw QuicCloseException(end = end, circumstance = during)

private fun exceptionOf(
    failure: Raised,
    during: QuicCloseCircumstance,
): Exception =
    when (failure) {
        is Raised.ConnEnded -> closeOf(failure.end, during)
        is Raised.PastClose -> QuicCloseException(end = publicEndOf(failure.end), circumstance = QuicCloseCircumstance.Ended)
        is Raised.WriteRefused ->
            when (failure.code) {
                QUICHE_ERR_STREAM_STOPPED -> QuicStreamException(failure.stream.id, QuicStreamAbort.StopSending(failure.peer))
                QUICHE_ERR_STREAM_RESET -> QuicStreamException(failure.stream.id, QuicStreamAbort.ResetStream(failure.peer))
                else -> QuicStreamWriteFailed(failure.stream.id, failure.code)
            }
        is Raised.ReadRefused ->
            QuicStreamReadException(
                failure.stream.id,
                if (failure.code == QUICHE_ERR_INVALID_STREAM_STATE) {
                    QuicStreamReadError.InvalidStreamState
                } else {
                    QuicStreamReadError.Quiche(failure.code)
                },
            )
        is Raised.Thrown -> failure.exception
        is Raised.StreamClosed -> QuicStreamClosedException(failure.stream.id, failure.side)
        is Raised.ReadInProgress -> QuicStreamReadException(failure.stream.id, QuicStreamReadError.ReadInProgress)
        is Raised.NoSuchDirection -> QuicStreamDirectionAbsent(failure.stream.id, failure.side)
        is Raised.Typed -> QuicTypedStreamException(failure.stream.id, failure.failure)
        is Raised.NotNative ->
            QuicNativeMemoryRequiredException.forBuffer(
                QuicWriteTarget.Stream(failure.stream.id),
                failure.buffer,
            )
        is Raised.FactoryNotNative ->
            QuicNativeMemoryRequiredException.forBuffer(QuicWriteTarget.Datagram, failure.buffer)
        is Raised.RouteUnresolved -> UnresolvedRouteSourceException(failure.reason)
        is Raised.ChainRefused -> ServerCertificateRejectedException(failure.rejection)
        is Raised.LoopsClosed ->
            when (val end = failure.end) {
                is LoopEnd.Closed -> CoreLoopsClosed(end)
                is LoopEnd.Failed -> CoreLoopsClosed(end)
            }
        is Raised.StreamsHandled -> QuicStreamsAlreadyHandledException()
        is Raised.SocketRefused -> failure.refusal
        is Raised.SpecLayoutRefused -> CoreSpecLayoutMismatch(failure.mismatch)
        is Raised.NetworkRefused -> failure.refusal
        is Raised.RadioUnavailable -> PinnedRadioUnavailableException(failure.radio, failure.reason)
        is Raised.AccessDenied ->
            QuicCloseException(
                end = QuicConnectionEnd.AccessDenied(failure.denial),
                circumstance = QuicCloseCircumstance.HandshakeFailed,
            )
    }

/**
 * What a connect whose handshake never completed raises for [end]. A loop that stopped under the connect is the stopped
 * loop a connect placed after the stop meets: one answer, whichever came first.
 */
internal fun connectEnded(end: ConnEnd): Raised =
    when (end) {
        is ConnEnd.LoopFailed -> Raised.LoopsClosed(end.loop)
        is ConnEnd.LoopStopped -> Raised.LoopsClosed(LoopEnd.Closed)
        else -> Raised.ConnEnded(end)
    }

/** The close exception for [end]: its public end and the circumstance it names. */
internal fun closeOf(
    end: ConnEnd,
    during: QuicCloseCircumstance,
): QuicCloseException = QuicCloseException(end = publicEndOf(end), circumstance = end.circumstance(during))

/** The same exception a 4.x stream deadline raises, built where it is thrown from, so callers see one type. */
@Suppress("UNUSED_PARAMETER") // the bound is the caller's; the exception type is the contract
private fun <T> CancellableContinuation<T>.timeOut(bound: Duration) {
    suspend { legacyStreamDeadlinePassed() }.startCoroutine(Continuation(EmptyCoroutineContext) { it.onFailure(::resumeWithException) })
}

/** A connect's loop, or set of loops, stopped for [end] before its handshake completed; the failure that stopped it is the cause. */
internal class CoreLoopsClosed : IllegalStateException {
    val end: LoopEnd

    constructor(end: LoopEnd.Closed) : super() {
        this.end = end
    }

    constructor(end: LoopEnd.Failed) : super(end.failure) {
        this.end = end
    }
}

/** The platform refused the thread a loop needs, with [thrown]: nothing was opened, and the call may be made again. */
internal fun loopThreadRefused(thrown: Throwable): Nothing = throw CoreLoopThreadRefused(thrown)

internal class CoreLoopThreadRefused(
    thrown: Throwable,
) : IllegalStateException(thrown)

/** A send queue read a queued place as vacant: its counts and its array disagree, a defect in the queue itself. */
internal fun sendSlotVacant(slot: Long): Nothing = throw SendSlotVacant(slot)

/** A send queue's place [slot] was queued and held no chunk. */
internal class SendSlotVacant(
    val slot: Long,
) : IllegalStateException()

/** A send queue's counts put the head's bytes past the end of the chunk that holds them: a defect in the queue itself. */
internal fun sendPastChunkEnd(past: SendPastChunkEnd): Nothing = throw past

/**
 * The chunk at place [slot] holds the head's bytes from [from] within it, and the queue counted [length] of them, past
 * [bound], where its memory or its bytes end. [queued] and [sent] are the queue's byte counts and [headStart] the count
 * of the chunk's first byte, as the loop read them.
 */
internal class SendPastChunkEnd(
    val slot: Long,
    val from: Long,
    val length: Long,
    val bound: Int,
    val queued: Long,
    val sent: Long,
    val headStart: Long,
) : IllegalStateException()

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
