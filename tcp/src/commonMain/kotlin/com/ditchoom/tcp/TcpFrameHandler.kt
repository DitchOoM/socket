@file:OptIn(InternalSocketApi::class, InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.io.ByteIn
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.End
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.SlowStep
import com.ditchoom.transport.StepHeld
import com.ditchoom.transport.StepSite
import kotlin.coroutines.Continuation

/**
 * The handler of a connection's frames. It starts on the connection's own thread, in the pass that read the frame, and runs there
 * until it returns or actually suspends:
 * - a handler that returns without suspending costs one callback: no hand-off, its replies leave in the pass's one send;
 * - a handler that suspends (a [TcpReply.send] that waits because the peer is behind, the caller's own I/O) stops the
 *   connection's reads, and the frames after it wait. It continues **where the operation it awaited completes**: on the
 *   connection's own thread when that is where it completed (our own I/O, a timer, another link on the same loop), on a worker
 *   when it completed anywhere else (a database driver's thread, another pool). The connection reads again once it and the
 *   frames it held back are done.
 *
 * Frames are handled one at a time, in the sender's order, and replies leave in that order.
 *
 * **[value] is borrowed** until this returns, also across a suspension: the bytes it reads stay the connection's own, kept for
 * it, and a read after the handler returned throws [com.ditchoom.buffer.ViewGone].
 *
 * A handler that holds the connection's thread longer than the config's [SlowStep] before it returns or suspends is reported
 * as [StepHeld] at [StepSite.LoopCallback]. What it throws ends the connection as the connection's [OnThrow] says (the owner's setting, resolved when it was opened): [OnThrow.Cut], the default, resets it; [OnThrow.Finish] closes it gracefully. Its end is [End.Threw] either way.
 *
 * **The end.** When the sender finishes in order ([End.PeerFinished]), every frame that arrived whole is handled to its end, also by a handler
 * that waits, however long, and its replies go out before [onEnd] is told, on every platform. Only a reset, a close by this side or a reply
 * that could not be written ends the connection before that: a handler that waits is then cancelled at its suspension point, and [onEnd] says
 * why at once. A connection reads nothing while a handler waits on its thread, so a reset can show itself only when the next reply is written;
 * where every handler runs on a worker (under TLS, on Apple and on Node.js) this side's own close, too, is seen only then, or once the handler
 * returned.
 *
 * How long replies wait for a peer that reads nothing is the connection's [writePolicy][TcpConnection.writePolicy] to say, for each write: one
 * that passes ends the connection. The default sets no limit, so a peer that stays connected and never reads keeps the connection, its replies
 * and a handler that waits in `send` until this side closes it, also when that peer has finished sending. Set a
 * [Deadline.Within][com.ditchoom.io.Deadline.Within] where peers are not trusted.
 *
 * Allocation: a handler that calls no suspend function allocates nothing per frame; one whose **last** call is a
 * [TcpReply.send] allocates nothing on a JVM server (the tail call needs no continuation). A handler that does more after a
 * suspend call costs one continuation object per frame, the Kotlin compiler's. [TcpReply.trySend] is the form that never costs.
 */
fun interface TcpFrameHandler<T> {
    suspend fun onFrame(
        value: T,
        reply: TcpReply,
    )

    /**
     * The connection's reads ended, as [end] says; called once. After [End.PeerFinished] it is the last call: every handler has returned. Any
     * other end does not wait for a handler: one that is running then may still be, until it returns or comes to its next suspension point.
     */
    fun onEnd(end: End) {}
}

/**
 * Handles this connection's frames of [codec] with [handler] (see [TcpFrameHandler]): each frame is decoded where its size and
 * the codec's cost class say (see [com.ditchoom.io.decode.DecodePolicy]) and handed to [handler] with the connection's [TcpReply].
 * A frame the codec cannot decode, or one over [maxFrameBytes], ends the connection. Never suspends itself; safe from any
 * thread, a main thread included.
 *
 * It goes on where the connection's reads stopped: what they had taken from the socket and left is handled first. Not from inside a read's
 * block, which is still a read ([TcpReceiving.NotReceiving.AlreadyReading]).
 *
 * [maxReplyBytes] is the most the connection's reply buffer grows to (it starts small and follows what the replies need).
 * [replies] names the codecs the handler replies with: one whose type-level maximum is larger than [maxReplyBytes] is refused
 * here as [TcpReceiving.NotReceiving.ReplyTooLarge]. Replies of any size still go: bigger ones leave from memory of their own.
 *
 * ```kotlin skip="the codecs are the protocol's own"
 * connection.receiveFrames(RequestCodec) { request, reply -> reply.send(answer(request), ResponseCodec) }
 * ```
 */
fun <T, C> TcpConnection.receiveFrames(
    codec: C,
    maxFrameBytes: ByteCount = this.maxFrameBytes,
    maxReplyBytes: ByteCount = DEFAULT_REPLY_CAP,
    replies: List<Codec<*>> = emptyList(),
    handler: TcpFrameHandler<T>,
): TcpReceiving where C : Decoder<T>, C : FrameDetector {
    for (reply in replies) {
        val largest =
            reply.wireSize.fold(
                exact = { it },
                atLeast = { _, _ -> null },
                atMost = { most, _ -> most },
                between = { _, most, _ -> most },
            )
        if (largest != null && largest > maxReplyBytes) return TcpReceiving.NotReceiving.ReplyTooLarge(largest, maxReplyBytes)
    }
    // Every socket's reads are a TcpReads: its injected memory and clock are the handler's, and what it counts is the observer's.
    val reads = (this as ByteIn).scopedReads as? TcpReads ?: error("receiveFrames needs a connection made by this library")
    val feed =
        FrameFeed(
            decoder = codec,
            framing = codec,
            maxFrameBytes = maxFrameBytes,
            handler = handler,
            link = this,
            memory = reads.receiveMemory,
            clock = reads.receiveClock,
            replyCap = maxReplyBytes,
            heldBoundNanos = reads.heldBoundNanos,
            watch = { took, bound -> reads.loopCallbackHeld(took, bound) },
            sent = { count -> reads.repliesSent(count) },
            received = { bytes -> reads.counted(bytes) },
            failed = { thrown ->
                // As the connection's owner says (OnThrow): cut with a reset, or finish with a graceful close. No owner: cut.
                val owner = reads.ownership
                if (owner != null) {
                    owner.handlerThrew(thrown)
                } else {
                    reads.threw(thrown)
                    abort()
                }
            },
        )
    // What earlier reads hold is the receiver's first: a loop is given it, and a worker reads it through the reads themselves.
    return reads.handOver(
        inRead = { TcpReceiving.NotReceiving.AlreadyReading },
        over = { end -> TcpReceiving.NotReceiving.Ended(end) },
    ) { given ->
        when (this) {
            is LoopReceivable -> installOnLoop(feed, given)
            else -> feed.runOnWorkers(this)
        }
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
