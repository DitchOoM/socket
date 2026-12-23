package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.reportOnThisThread
import com.ditchoom.quic.AbortWhy
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.life.Tier
import com.ditchoom.quic.quiche.core.life.Tiers
import com.ditchoom.quic.quiche.core.observe.StreamSide
import com.ditchoom.quic.quiche.core.sched.HandlerLane
import com.ditchoom.quic.quiche.core.sched.HandlerObservation
import com.ditchoom.quic.quiche.core.sched.HandlerSite
import com.ditchoom.quic.quiche.core.udp.Thrown
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlin.jvm.JvmInline

/** What [handleStreams] answered. */
internal sealed interface StreamsHandled {
    /** The connection ended with [end], and every handler it started has returned. */
    class Ended(
        val end: ConnEnd,
    ) : StreamsHandled

    /** Another call handles this connection's streams: a connection's streams are handled by one call. */
    data object AlreadyHandling : StreamsHandled
}

/** The application error code a stream is reset with when its handler fails: the application's code space, so its choice. */
@JvmInline
internal value class HandlerResetCode(
    val code: QuicAppErrorCode,
) {
    companion object {
        /** The default, `0x2`. */
        val Default = HandlerResetCode(QuicAppErrorCode(0x2L))
    }
}

/**
 * Runs [handler] for every stream the peer opens on this connection, handed each as [shape] makes it, on the threads of its endpoint's pool, one step of
 * this connection's handlers at a time, and returns once the connection has ended and every handler has returned.
 *
 * - A new stream's handler coroutine is made on a pool thread: the loop only resumes the acceptor with the stream.
 * - A handler that fails (throws while its connection is open and it is not cancelled, a `CancellationException` of its
 *   own, such as a timeout's, included) is reported as [HandlerObservation.Failed] and its stream is reset with
 *   [resetCode], unless the handler reset it as it ended; an `Error` is also told to the thread's uncaught handler, as
 *   the process tier is. Other streams and the connection go on.
 * - Nothing cancels a handler: once the connection ends its stream calls stop waiting, and each handler runs to its
 *   own return, after the endpoint's close has returned too if it is that long.
 * - The caller resumes from a pool thread, or from the default dispatcher once the endpoint has stopped: never from a
 *   loop.
 */
internal suspend fun <S> CoreConnection.handleStreams(
    resetCode: HandlerResetCode,
    handled: Handled,
    shape: (IncomingStream) -> S,
    handler: suspend (S) -> Unit,
): StreamsHandled =
    when (val claimed = handlers.claim(handled)) {
        is HandlerClaim.Taken -> StreamsHandled.AlreadyHandling
        is HandlerClaim.Refused -> withContext(Dispatchers.Default) { StreamsHandled.Ended(edge.closed.await().end) }
        is HandlerClaim.Claimed ->
            try {
                // The caller is resumed from [HandlerClaim.Claimed.after]: the acceptor's lane may be the loop's.
                withContext(claimed.after) {
                    withContext(claimed.lane + HandlerSite.Accepting) {
                        supervisorScope {
                            val acceptor = Acceptor(this@handleStreams, claimed.lane, resetCode, handled, handler, this)
                            while (acceptor.acceptOne(shape) == Accepting.More) Unit
                        }
                        StreamsHandled.Ended(edge.closed.await().end)
                    }
                }
            } finally {
                handlers.left()
            }
    }

/** Whether the acceptor takes another stream. */
private enum class Accepting { More, Ended }

/** What one connection's acceptor starts each stream's handler with, made once for the connection. */
private class Acceptor<S>(
    val connection: CoreConnection,
    val lane: HandlerLane,
    val resetCode: HandlerResetCode,
    /** Which of the peer's streams it takes. */
    val handled: Handled,
    val handler: suspend (S) -> Unit,
    /** The acceptor's own scope, which ends its accepting once it is cancelled. */
    val accepting: CoroutineScope,
) {
    /** The acceptor's scope without its site: a handler's context is this one and the handler's own site. */
    val handlers: CoroutineScope = CoroutineScope(accepting.coroutineContext.minusKey(HandlerSite))
}

/**
 * Takes the next stream the peer opens and starts its handler. Only the connection's end ends the accepting: its close
 * fails the receive. Anything else that fails it is reported as [HandlerObservation.AcceptFailed], and the next is taken.
 * Inline, as is the receive: the acceptor waits for each stream in its own suspend frame, made once.
 */
private suspend inline fun <S> Acceptor<S>.acceptOne(shape: (IncomingStream) -> S): Accepting =
    handlerCode(failed = { failure -> acceptFailed(failure) }) {
        // A plain receive resumes with the stream itself, where a catching one would box its result per stream.
        val incoming = connection.shaped(connection.edge.incoming.receive(handled))
        val stream = shape(incoming)
        // Started at once, on this thread and this step: the handler's coroutine is made here, on the pool.
        val site = HandlerSite.Stream(incoming.id.id)
        val placing =
            lane.stepTurnsTo(
                site,
                timed = { at -> connection.handlers.placing(connection.ops, incoming.id.id, at) },
                untimed = { connection.handlers.placing(connection.ops, incoming.id.id) },
            )
        when (val placed = placing) {
            // A stream placed apart starts on the loop at once, timed as its first step; one placed on the workers goes there.
            is Placement.Seated ->
                when (placed.seat.side()) {
                    StreamSide.Loop -> {
                        handlers.launch(site + placed.seat, CoroutineStart.UNDISPATCHED) { serve(this, incoming, stream) }
                        placed.seat.firstStepped(lane.timedTurnTo(HandlerSite.Accepting))
                    }
                    StreamSide.Workers -> {
                        // ATOMIC: the peer's stream is the handler's to close from here, so the handler starts even when its
                        // scope is cancelled before the coroutine's first dispatch on the workers. Not startOwed: the handler is served with
                        // its own coroutine as the scope, and its end is said inside, in [serve].
                        @Suppress("ATOMIC_START")
                        handlers.launch(site + placed.seat, CoroutineStart.ATOMIC) { serve(this, incoming, stream) }
                        lane.stepTurnsTo(HandlerSite.Accepting)
                    }
                }
            // The acceptor's scope runs on the acceptor's lane: the handler is started there, as the acceptor's own step.
            is Placement.OnLane -> {
                handlers.launch(site, CoroutineStart.UNDISPATCHED) { serve(this, incoming, stream) }
                lane.stepTurnsTo(HandlerSite.Accepting)
            }
        }
        Accepting.More
    }

private fun Acceptor<*>.acceptFailed(failure: Throwable): Accepting {
    if (failure is QuicCloseException || !accepting.isActive || connection.edge.end() is EdgeEnd.Ended) return Accepting.Ended
    connection.handlers.report(HandlerObservation.AcceptFailed(lane.connection, Thrown(failure)))
    processTier(failure)
    return Accepting.More
}

private suspend inline fun <S> Acceptor<S>.serve(
    scope: CoroutineScope,
    incoming: IncomingStream,
    stream: S,
) {
    handlerCode(failed = { failure -> handlerFailed(scope, incoming, failure) }) { handler(stream) }
}

/** A handler ended by its connection's close, or cancelled, has not failed; one that failed is reported, then its stream. */
private fun Acceptor<*>.handlerFailed(
    scope: CoroutineScope,
    stream: IncomingStream,
    failure: Throwable,
) {
    if (failure is QuicCloseException || !scope.isActive) return
    connection.handlers.report(HandlerObservation.Failed(lane.connection, HandlerSite.Stream(stream.id.id), Thrown(failure)))
    failStream(stream, resetCode)
    processTier(failure)
}

/** An `Error` reaches the thread's uncaught handler, as the process tier says; an exception goes no further. */
private fun processTier(failure: Throwable) {
    when (Tiers.of(failure)) {
        Tier.Connection -> Unit
        Tier.Process -> reportOnThisThread(failure)
    }
}

/** The stream [peer] is, shaped by its direction: both halves, or the receiving half alone. */
private fun CoreConnection.shaped(peer: PeerStream): IncomingStream = halves.incomingOf(peer)

/** Fails [stream] for its peer with [code]: STOP_SENDING for the peer's direction, and RESET_STREAM for ours if it has one. */
private fun failStream(
    stream: IncomingStream,
    code: HandlerResetCode,
) {
    when (stream) {
        is IncomingStream.Bidirectional -> {
            stream.stream.receive.stop(code.code)
            stream.stream.send.reset(code.code, AbortWhy.AppAsked)
        }
        is IncomingStream.ReceiveOnly -> stream.receive.stop(code.code)
    }
}
