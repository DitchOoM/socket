package com.ditchoom.quic

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.LoopView
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameTooLargeException
import com.ditchoom.buffer.codec.ViewCodec
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.decode.DecodePlace
import com.ditchoom.io.decode.DecodePolicy
import com.ditchoom.io.decode.FrameLook
import com.ditchoom.outcome.End

/**
 * A quick callback for each frame of a codec, with the stream's send side to reply on. It must not suspend or block: it runs on
 * the network loop's thread in the pass that read the frame when the frame is small enough for the loop's turn, so a reply
 * queued with [QuicSendStream.trySend] leaves in that same pass; a large frame is handed to the connection's handler lane.
 *
 * **[value] is borrowed.** The codec of a loop callback is a [ViewCodec]: [value] is a view over the stream's received bytes,
 * nothing copied, and it is valid only until this returns, when the bytes are the stream's again. Use it inside the callback;
 * copy what must outlive it into a buffer you own. A read of a view after this returned throws
 * [com.ditchoom.buffer.ViewGone], on every platform: the codec decodes from a checked view ([LoopView]), never the raw bytes. A codec that is not a [ViewCodec] is never run on
 * the loop: its frames are decoded and handed to this callback on the connection's handler lane, where [value] is the
 * same borrowed value.
 */
fun interface NonSuspendingQuicFrameHandler<T> {
    fun onFrame(
        value: T,
        reply: QuicSendStream,
    )
}

/**
 * Receives this stream's frames of [codec] without suspending: each frame is decoded where its size and the codec's cost class
 * say (see [com.ditchoom.io.decode.DecodePolicy]) and handed to [callback] together with [QuicStream.send].
 * A frame the codec cannot decode, or over [maxFrameBytes], gives the stream up as any receiver that throws does.
 *
 * ```kotlin skip="the codecs are the protocol's own"
 * stream.receiveFrames(PingCodec) { ping, reply -> reply.trySend(Pong(ping.n), PongCodec) }
 * ```
 *
 * A reply refused as [com.ditchoom.outcome.BusyKind.Sender] means another thread of the app is sending on this stream at that moment; the reply was not queued.
 */
@OptIn(InternalIoApi::class)
fun <T, C> QuicStream.receiveFrames(
    codec: C,
    maxFrameBytes: ByteCount = this.maxFrameBytes,
    callback: NonSuspendingQuicFrameHandler<T>,
): StreamReceive where C : Decoder<T>, C : FrameDetector = receive.receive(FrameReceiver(codec, codec, maxFrameBytes, send, callback))

/** The receiver [receiveFrames] registers. */
@OptIn(InternalIoApi::class, InternalBufferApi::class, InternalQuicApi::class)
internal class FrameReceiver<T>(
    private val decoder: Decoder<T>,
    private val framing: FrameDetector,
    private val maxFrameBytes: ByteCount,
    private val reply: QuicSendStream,
    private val callback: NonSuspendingQuicFrameHandler<T>,
    private val policy: DecodePolicy = DecodePolicy.Measured,
) : QuicStreamReceiver {
    private val bound = maxFrameBytes.toIntClamped()
    private val look = FrameLook()

    // The one view a frame's codec reads, lent per frame and ended when the callback returns: nothing allocated per frame.
    private val view = LoopView()

    override fun placeFor(held: ReadBuffer): ReceiverPlace {
        // Only a codec that decodes to a view of the bytes it is given may run here: its value is borrowed, never an owned copy.
        if (decoder !is ViewCodec<*>) return ReceiverPlace.Handlers
        val declared = look.declaredBytes(held, framing)
        // A frame whose size is not known yet has nothing to decode: the loop takes it, and takes nothing.
        if (declared < 0 || declared > bound) return ReceiverPlace.Loop
        return when (policy.place(decoder, declared.toInt())) {
            DecodePlace.Loop -> ReceiverPlace.Loop
            DecodePlace.Worker -> ReceiverPlace.Handlers
        }
    }

    override fun onBytes(bytes: ReadBuffer) {
        while (bytes.remaining() > 0) {
            val declared = look.declaredBytes(bytes, framing)
            if (declared < 0) return
            if (declared < 1 || declared > bound) throw FrameTooLargeException(declared, maxFrameBytes)
            if (declared > bytes.remaining()) return
            val start = bytes.position()
            val limit = bytes.limit()
            bytes.setLimit(start + declared.toInt())
            view.lend(bytes)
            try {
                val value =
                    try {
                        // A codec that decoded to the view itself gets this frame's slice: the view is lent again next frame.
                        view.valueOf(decoder.decode(view, DecodeContext.Empty))
                    } finally {
                        bytes.setLimit(limit)
                        bytes.position(start + declared.toInt())
                    }
                callback.onFrame(value, reply)
            } finally {
                view.end()
            }
        }
    }

    override fun onEnd(end: End) {
        // Owed after the peer's end, even while a send of the app holds the stream's sender: never dropped as Busy.
        reply.finishOwed()
    }
}
