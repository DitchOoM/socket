@file:OptIn(InternalSocketApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.ViewCodec
import com.ditchoom.io.decode.DecodePolicy
import com.ditchoom.outcome.End
import kotlinx.coroutines.Runnable

/**
 * A quick callback for each frame of a codec, with the connection's send side to reply on. It must not suspend or block: it
 * runs on the connection's own thread, in the pass that read the frame, when the frame is small enough for the thread's turn,
 * so a reply made with [TcpReply.trySend] leaves in that same pass, in one send for every reply of the pass. A frame too large
 * or too costly for the thread's turn (see [DecodePolicy]) is handed to a worker instead, where the same callback runs, in order.
 *
 * **[value] is borrowed.** The codec of a loop callback is a [ViewCodec]: [value] is a view over the connection's received bytes,
 * nothing copied, valid only until this returns, when the bytes are the connection's again. Use it inside the callback and copy
 * what must outlive it into memory you own. A read of a view after this returned throws [com.ditchoom.buffer.ViewGone], on
 * every platform. A codec that is not a [ViewCodec] never runs on the connection's thread: its frames are decoded and handed to
 * this callback on a worker.
 *
 * A callback that holds the thread longer than a turn is reported to the observer as [StepHeld] at [StepSite.LoopCallback].
 * What the callback throws ends the connection: it is reset, and its end is [End.Threw].
 */
fun interface TcpFrameCallback<T> {
    fun onFrame(
        value: T,
        reply: TcpReply,
    )

    /** The connection's reads ended, as [end] says; called once, last, on the thread that found out. */
    fun onEnd(end: End) {}
}

/** What [receiveFrames] came to. */
sealed interface TcpReceiving {
    /** The callback is called for every frame from here on. */
    data object Receiving : TcpReceiving

    sealed interface NotReceiving : TcpReceiving {
        /** A read or another receiver has the connection: a connection has one reader at a time. */
        data object AlreadyReading : NotReceiving

        /** The connection gives no more, as [end] says. */
        data class Ended(
            val end: End,
        ) : NotReceiving
    }
}

/**
 * Receives this connection's frames of [codec] without suspending: each frame is decoded where its size and the codec's cost
 * class say (see [DecodePolicy]) and handed to [callback] with the connection's [TcpReply]. A frame the codec cannot decode,
 * or one over [maxFrameBytes], ends the connection.
 *
 * ```
 * connection.receiveFrames(PingCodec) { ping, reply -> reply.trySend(Pong(ping.n), PongCodec) }
 * ```
 *
 * On a connection that runs on its own loop (the JVM's default TCP) a small frame is decoded and answered on the loop's thread
 * with no hand-off to a worker; elsewhere, and for a large frame, a worker runs it. The callback's code is the same.
 * Safe from any thread, a main thread included: it never suspends.
 */
fun <T, C> TcpConnection.receiveFrames(
    codec: C,
    maxFrameBytes: ByteCount = this.maxFrameBytes,
    replyBytes: ByteCount = DEFAULT_REPLY_BYTES,
    callback: TcpFrameCallback<T>,
): TcpReceiving where C : Decoder<T>, C : FrameDetector = receiveWith(codec, maxFrameBytes, replyBytes, FrameDelivery.Quick(callback))

/**
 * A connection that can run a [FrameFeed] on its own thread, with the pass's replies sent by [ReplyNow]. The JVM's seat does.
 */
@InternalSocketApi
interface LoopReceivable {
    /** Installs [receiver]: what [receiveFrames] answers. Never suspends; any thread. */
    fun installOnLoop(receiver: FrameFeed<*>): TcpReceiving

    /** Called by the connection to send bytes: the reply path of the loop's thread. */
    val replies: ReplyNow
}

/**
 * The loop thread's way to send without suspending: [sendNow] writes all of [bytes] at once when the socket takes them (answers
 * true) or else takes them on (answers false) and calls [done] when [bytes] may be reused.
 */
@InternalSocketApi
interface ReplyNow {
    fun sendNow(
        bytes: PlatformBuffer,
        done: Runnable,
    ): Boolean
}

/** The default room for a pass's replies. */
val DEFAULT_REPLY_BYTES: ByteCount = 16_384.bytes

/** What the connection's thread does after [FrameFeed.onChunk]. */
@InternalSocketApi
enum class ChunkUse {
    /** Read on; the chunk is the connection's again. */
    Read,

    /** Stop reading until the feed resumes it; the chunk is the connection's again. */
    Pause,

    /**
     * Stop reading, and the feed keeps the chunk: a handler that suspended still reads it. The feed hands it back through
     * [KeptChunks] when it is done with it, and then resumes reading.
     */
    Kept,
}

/** Takes back a chunk the feed kept ([ChunkUse.Kept]). Any thread; the connection gives it back on its own. */
@InternalSocketApi
fun interface KeptChunks {
    fun giveBack(chunk: PlatformBuffer)
}
