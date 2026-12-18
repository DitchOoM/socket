@file:OptIn(InternalSocketApi::class, InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.io.ByteIn
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.End
import kotlin.coroutines.Continuation

/**
 * A frame handler that may suspend. It starts on the connection's own thread, in the pass that read the frame, and runs there
 * until it returns or actually suspends:
 * - a handler that returns without suspending costs what a [TcpFrameCallback] costs: no hand-off, its replies leave in the
 *   pass's one send;
 * - a handler that suspends (a [TcpReply.send] that waits for room, the caller's own I/O) stops the connection's reads: it
 *   continues on a worker, the frames after it wait, and the connection reads again once it and the frames it held back are done.
 *
 * Frames are handled one at a time, in the sender's order, and replies leave in that order.
 *
 * **[value] is borrowed** until this returns, also across a suspension: the bytes it reads stay the connection's own, kept for
 * it, and a read after the handler returned throws [com.ditchoom.buffer.ViewGone].
 *
 * A handler that holds the connection's thread longer than the config's [SlowStep] before it returns or suspends is reported
 * as [StepHeld] at [StepSite.LoopCallback]. What it throws ends the connection: it is reset, and its end is [End.Threw].
 */
fun interface TcpFrameHandler<T> {
    suspend fun onFrame(
        value: T,
        reply: TcpReply,
    )

    /** The connection's reads ended, as [end] says; called once, last. A handler suspended then is cancelled first. */
    fun onEnd(end: End) {}
}

/**
 * Handles this connection's frames of [codec] with [handler], which may suspend (see [TcpFrameHandler]). Never suspends itself;
 * safe from any thread.
 *
 * ```
 * connection.handleFrames(RequestCodec) { request, reply -> reply.send(answer(request), ResponseCodec) }
 * ```
 */
fun <T, C> TcpConnection.handleFrames(
    codec: C,
    maxFrameBytes: ByteCount = this.maxFrameBytes,
    replyBytes: ByteCount = DEFAULT_REPLY_BYTES,
    handler: TcpFrameHandler<T>,
): TcpReceiving where C : Decoder<T>, C : FrameDetector = receiveWith(codec, maxFrameBytes, replyBytes, FrameDelivery.Suspending(handler))

/** What a [FrameFeed] hands its frames to: a quick callback, or a handler that may suspend. */
@InternalSocketApi
sealed interface FrameDelivery<T> {
    fun ended(end: End)

    class Quick<T>(
        val callback: TcpFrameCallback<T>,
    ) : FrameDelivery<T> {
        override fun ended(end: End) = callback.onEnd(end)
    }

    class Suspending<T>(
        val handler: TcpFrameHandler<T>,
    ) : FrameDelivery<T> {
        override fun ended(end: End) = handler.onEnd(end)
    }
}

internal fun <T, C> TcpConnection.receiveWith(
    codec: C,
    maxFrameBytes: ByteCount,
    replyBytes: ByteCount,
    delivery: FrameDelivery<T>,
): TcpReceiving where C : Decoder<T>, C : FrameDetector {
    // Every socket's reads are a SocketReads: its injected memory and clock are the callback's, and what it counts is the observer's.
    val reads = (this as ByteIn).scopedReads as? SocketReads ?: error("receiveFrames needs a connection made by this library")
    val feed =
        FrameFeed(
            decoder = codec,
            framing = codec,
            maxFrameBytes = maxFrameBytes,
            delivery = delivery,
            link = this,
            memory = reads.receiveMemory,
            clock = reads.receiveClock,
            replyBytes = replyBytes,
            heldBoundNanos = reads.heldBoundNanos,
            watch = { took, bound -> reads.loopCallbackHeld(took, bound) },
            sent = { count -> reads.repliesSent(count) },
            received = { bytes -> reads.counted(bytes) },
            failed = { thrown ->
                reads.threw(thrown)
                abort()
            },
        )
    return when (this) {
        is LoopReceivable -> installOnLoop(feed)
        else -> feed.runOnWorkers(this)
    }
}

/**
 * Starts this suspend function on the calling thread with [completion] and answers what it returned, or `COROUTINE_SUSPENDED`
 * when it suspended (then [completion] is resumed when it is done). Nothing is allocated for the start itself.
 */
internal expect fun <R> (suspend R.() -> Unit).startOnThisThread(
    receiver: R,
    completion: Continuation<Unit>,
): Any?
