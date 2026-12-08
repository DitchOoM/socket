package com.ditchoom.socket.internal.io

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameTooLargeException
import com.ditchoom.buffer.codec.PeekResult
import com.ditchoom.socket.DecoderFindsNoFrames
import kotlin.coroutines.cancellation.CancellationException

/** The frames in the bytes a link holds. Touched only by whoever has the link's reading turn. */
internal class HeldFrames {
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
        max: Int,
    ): Next {
        val remaining = held.remaining()
        size = 1
        if (remaining == 0) return Next.Partial
        val peek =
            try {
                framing.peekFrameSize(HeldBytes(held))
            } catch (_: FrameTooLargeException) {
                return Next.TooLong
            } catch (refused: Exception) {
                if (refused is CancellationException) throw refused
                return Next.Endless
            }
        size =
            when (peek) {
                is PeekResult.Complete -> peek.bytes
                PeekResult.NeedsMoreData -> if (remaining >= max) return Next.TooLong else remaining + 1
                PeekResult.NoFraming -> throw DecoderFindsNoFrames()
            }
        return when {
            size <= 0 -> Next.Endless
            size > max -> Next.TooLong
            size <= remaining -> Next.Whole
            else -> Next.Partial
        }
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

    /** Past the frame: its value is let go, and the bytes after it are there to read again. */
    fun leave(bytes: ReadBuffer) {
        value = Unit
        bytes.setLimit(heldEnd)
        bytes.position(frameEnd)
    }
}
