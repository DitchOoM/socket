@file:OptIn(InternalIoApi::class, ProtocolAuthor::class)

package com.ditchoom.http

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.UnnamedFailures
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LengthMismatch
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.NotEncoded
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.TooLarge
import com.ditchoom.sansio.asEnd
import com.ditchoom.transport.NotOpened

// The one place where what the layers below answer a call (an End, a dial's NotOpened, a Busy, an HttpFailure, what an interceptor says) becomes the
// name an app reads: one function for each type, each an exhaustive `when` over the sealed family it reads, with no `else`. What no case of the type can
// name is told to [UnnamedFailures] and still answered, with the failure inside, so nothing is lost.

/**
 * [failure] as the reason a request did not go. [sent] decides nothing here: the caller knows that nothing left, and this says why in the words of
 * [RequestNotSent]. An end of the connection before the head went is [RequestNotSent.NotProcessed] (nothing reached the peer, so the protocol
 * guarantees it did nothing), or [RequestNotSent.ClientClosed] when this side closed the connection (a scope that ended is a [RequestNotSent.NoConnection] with its [NotOpened.OwnerEnded]).
 */
@InternalHttpApi
public fun requestNotSent(failure: Failure): RequestNotSent {
    if (failure is RequestNotSent) return failure
    return when (failure) {
        is NotOpened -> notSentByOpen(failure)
        is HttpFailure -> notSentByHttp(failure)
        is End -> notSentByEnd(failure)
        is Busy -> RequestNotSent.AllBusy(failure.what)
        is TooLarge -> HeadTooLarge(Limit.MessageBytes, failure.size, failure.max)
        is LengthMismatch -> RequestNotSent.BadCall.ContentLength(failure)
        is NotEncoded -> RequestNotSent.BadCall.ContentNotEncoded(failure)
        is DeadlinePassed -> unnamedNotSent(failure)
        // What is none of the families a layer below makes is what an interceptor of the app ended the call with.
        else -> RequestNotSent.Intercepted(failure)
    }
}

private fun notSentByOpen(failure: NotOpened): RequestNotSent =
    when (failure) {
        is NotOpened.OwnerEnded,
        is NotOpened.NameNotFound,
        is NotOpened.NoNetwork,
        is NotOpened.NoAnswer,
        is NotOpened.TurnedAway,
        is NotOpened.NotSecure,
        is NotOpened.NotAllowed,
        is NotOpened.NothingLeft,
        is NotOpened.BadSetup,
        is NotOpened.NotKnown,
        -> RequestNotSent.NoConnection(failure)
    }

private fun notSentByHttp(failure: HttpFailure): RequestNotSent =
    when (failure) {
        is RequestNotSent -> failure
        // These say what a server did with a request, or what came back: none is a request that did not go.
        is Silent,
        is AnsweredLater,
        is AnsweredNo,
        is TooManyInterimHeads,
        is StatusNotAllowedHere,
        is ContentUnreadable,
        -> unnamedNotSent(failure)
    }

private fun notSentByEnd(end: End): RequestNotSent =
    when (end) {
        is End.WeClosed -> RequestNotSent.ClientClosed
        is End.PeerClosed -> NotProcessed(end.code)
        is End.PeerReset -> NotProcessed(end.code)
        // An end that came before the head went: whatever it was, nothing reached the peer.
        End.PeerFinished,
        End.WeFinished,
        is End.WeReset,
        is End.Lost,
        is End.Violated,
        is End.Truncated,
        is End.Overrun,
        is End.Threw,
        -> NotProcessed(EndCode.None)
    }

private fun unnamedNotSent(failure: Failure): RequestNotSent {
    UnnamedFailures.told("send", failure)
    return RequestNotSent.Intercepted(failure)
}

/**
 * [failure] as the reason a request that left has no response. An [End] is [ResponseLost.ConnectionEnded], a silence [ResponseLost.NoAnswer], a
 * status the call cannot use [ResponseLost.TurnedAway], a response that is no HTTP [ResponseLost.NotUnderstood].
 */
@InternalHttpApi
public fun responseLost(failure: Failure): ResponseLost {
    if (failure is ResponseLost) return failure
    return when (failure) {
        is RequestNotSent -> ResponseLost.NextNotSent(failure)
        is End -> ResponseLost.ConnectionEnded(failure)
        is DeadlinePassed -> ResponseLost.NoAnswer.WaitPassed(failure)
        is HttpFailure -> lostByHttp(failure)
        // The call's own content was not its declared length, after the request began to leave: the call ended for that.
        is LengthMismatch -> ResponseLost.ConnectionEnded(failure.asEnd())
        is NotOpened,
        is Busy,
        is TooLarge,
        is NotEncoded,
        -> unnamedLost(failure)
        // What an app's interceptor ended the call with, after the request left.
        else -> ResponseLost.Intercepted(failure)
    }
}

private fun lostByHttp(failure: HttpFailure): ResponseLost =
    when (failure) {
        is ResponseLost -> failure
        is RequestNotSent -> ResponseLost.NextNotSent(failure)
    }

private fun unnamedLost(failure: Failure): ResponseLost {
    UnnamedFailures.told("answer", failure)
    return ResponseLost.ConnectionEnded(failure.asEnd())
}

/**
 * [failure] as the reason a call has no answer, [sent] saying whether the request may have left: [responseLost] when it did, [requestNotSent] when
 * it did not.
 */
@InternalHttpApi
public fun callFailed(
    failure: Failure,
    sent: Boolean,
): CallFailed =
    when {
        failure is ResponseLost -> failure
        failure is RequestNotSent -> if (sent) responseLost(failure) else failure
        sent -> responseLost(failure)
        else -> requestNotSent(failure)
    }

/**
 * [failure] as what a request already sent was answered with: what is a [CallFailed] already stays (a [RequestNotSent.NotProcessed] is still the peer's
 * word that it did nothing), anything else is a [ResponseLost].
 */
@InternalHttpApi
public fun answerFailed(failure: Failure): CallFailed = if (failure is CallFailed) failure else responseLost(failure)

/** [failure] as the reason trailers did not go: the stream's end, the wait that passed, or a field or version the trailers cannot have. */
@InternalHttpApi
public fun trailersNotSent(failure: Failure): TrailersNotSent {
    if (failure is TrailersNotSent) return failure
    return when (failure) {
        is End -> TrailersNotSent.Ended(failure)
        is DeadlinePassed -> TrailersNotSent.WaitPassed(failure)
        else -> {
            UnnamedFailures.told("closeWrite(trailers)", failure)
            TrailersNotSent.Ended(failure.asEnd())
        }
    }
}

/** [failure] as the reason an interim head did not go. */
@InternalHttpApi
public fun interimNotSent(failure: Failure): InterimNotSent {
    if (failure is InterimNotSent) return failure
    return when (failure) {
        is End -> InterimNotSent.Ended(failure)
        else -> {
            UnnamedFailures.told("interim", failure)
            InterimNotSent.Ended(failure.asEnd())
        }
    }
}
