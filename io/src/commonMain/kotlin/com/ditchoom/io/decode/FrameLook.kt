package com.ditchoom.io.decode

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.HeldBytes

/**
 * One reusable look at the bytes a stream holds, for the code that must find a frame's size on the connection's thread
 * without allocating: a [FrameDetector] peeks through it, and it answers a plain number. Made once for a stream; any
 * thread that has the stream's reading turn may use it.
 */
@InternalIoApi
class FrameLook {
    private var view: HeldBytes? = null

    /**
     * The total size the frame at [bytes]' position declares, `-1` when [framing] needs more bytes to say, cannot say, or
     * throws (the reading side finds out which, with the whole frame in hand).
     */
    fun declaredBytes(
        bytes: ReadBuffer,
        framing: FrameDetector,
    ): Long {
        val look = view?.also { it.rebind(bytes) } ?: HeldBytes(bytes).also { view = it }
        val framed =
            try {
                framing.frameSize(look)
            } catch (_: Exception) {
                return NOT_DECLARED
            }
        return framed.foldTotal(declared = { it }, needsMoreData = { NOT_DECLARED }, unframed = { NOT_DECLARED })
    }

    /** The size of the whole frame at [bytes]' position when all of it is held and within [bound], else `-1`. */
    fun wholeBytes(
        bytes: ReadBuffer,
        framing: FrameDetector,
        bound: Int,
    ): Int {
        val total = declaredBytes(bytes, framing)
        return if (total in 1..minOf(bytes.remaining().toLong(), bound.toLong())) total.toInt() else NOT_DECLARED.toInt()
    }

    companion object {
        const val NOT_DECLARED: Long = -1L
    }
}
