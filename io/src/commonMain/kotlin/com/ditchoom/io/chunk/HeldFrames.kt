package com.ditchoom.io.chunk

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameTooLargeException
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.io.DecoderFindsNoFrames
import com.ditchoom.io.InternalIoApi
import kotlin.coroutines.cancellation.CancellationException

/** The frames in the bytes a link holds. Touched only by whoever has the link's reading turn. */
@InternalIoApi class HeldFrames {
    /** The next frame: all here, only its start here, longer than allowed, or with no end that can be found. */
    enum class Next { Whole, Partial, TooLong, Endless }

    /** Bytes the next frame needs in one piece, as far as [find] could tell. */
    var size = 1
        private set

    /** What the receive that has the turn decoded. */
    var value: Any? = Unit
        private set

    private var frameEnd = 0
    private var heldEnd = 0

    /** Looks for the next frame in [held], of at most [max] bytes, with [framing]. */
    fun find(
        held: ReadBuffer,
        framing: FrameDetector,
        max: ByteCount,
    ): Next {
        if (held.remaining() == 0) {
            size = 1
            return Next.Partial
        }
        return locate(HeldBytes(held), held.remaining(), framing, max)
    }

    /** As [find], over the runs a link holds in [stream], which holds [remaining] bytes: nothing is joined to look. */
    fun find(
        stream: StreamProcessor,
        framing: FrameDetector,
        max: ByteCount,
    ): Next = locate(stream, stream.available(), framing, max)

    private fun locate(
        held: StreamProcessor,
        remaining: Int,
        framing: FrameDetector,
        max: ByteCount,
    ): Next {
        size = 1
        if (remaining == 0) return Next.Partial
        val most = max.inWholeBytes
        val framed =
            try {
                framing.frameSize(held)
            } catch (_: FrameTooLargeException) {
                return Next.TooLong
            } catch (refused: Exception) {
                if (refused is CancellationException) throw refused
                return Next.Endless
            }
        val total =
            framed.foldTotal(
                declared = { it },
                needsMoreData = { if (remaining >= most) return Next.TooLong else remaining + 1L },
                unframed = { throw DecoderFindsNoFrames() },
            )
        if (total <= 0 || total > most) return if (total <= 0) Next.Endless else Next.TooLong
        size = total.toInt()
        return if (size <= remaining) Next.Whole else Next.Partial
    }

    /** Bounds the held [bytes] to the frame [find] found whole; [leave] ends that. */
    fun enter(bytes: ReadBuffer) {
        frameEnd = bytes.position() + size
        heldEnd = bytes.limit()
        bytes.setLimit(frameEnd)
    }

    /** Decodes the frame [enter]ed in [bytes], lent as [lease]. */
    fun decode(
        bytes: ReadBuffer,
        decoder: Decoder<*>,
        lease: Long,
    ) {
        value = decoder.decode(LentView(lease, bytes), DecodeContext.Empty)
    }

    /** The frame [enter]ed was decoded already (by the thread that read its bytes): [decoded] is its value. */
    fun adopt(decoded: Any?) {
        value = decoded
    }

    /** Past the frame: its value is let go, and the bytes after it are there to read again. */
    fun leave(bytes: ReadBuffer) {
        value = Unit
        bytes.setLimit(heldEnd)
        bytes.position(frameEnd)
    }
}
